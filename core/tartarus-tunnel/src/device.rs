//! Packet devices: the Android tun file descriptor, an in-memory device for
//! tests, and the channel that feeds the userspace TCP/IP stack.

use std::future::Future;
use std::io;
use std::pin::Pin;
use std::task::{Context, Poll};

use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio::sync::mpsc;

/// Something that carries whole IP packets.
pub trait PacketIo: Send + Sync + 'static {
    fn recv<'a>(&'a self, buf: &'a mut [u8])
        -> impl Future<Output = io::Result<usize>> + Send + 'a;
    fn send<'a>(&'a self, pkt: &'a [u8]) -> impl Future<Output = io::Result<()>> + Send + 'a;
}

#[cfg(unix)]
pub use tun::TunDevice;

#[cfg(unix)]
mod tun {
    use super::*;
    use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
    use tokio::io::unix::AsyncFd;

    /// The VPN's tun interface. Each read returns one packet; each write sends one.
    pub struct TunDevice {
        fd: AsyncFd<OwnedFd>,
    }

    impl TunDevice {
        /// Takes ownership of `fd` (closed when the device drops).
        ///
        /// # Safety
        /// `fd` must be an open file descriptor that nothing else will close.
        pub unsafe fn from_raw(fd: RawFd) -> io::Result<Self> {
            let owned = OwnedFd::from_raw_fd(fd);
            let flags = libc::fcntl(fd, libc::F_GETFL);
            if flags < 0 || libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) < 0 {
                return Err(io::Error::last_os_error());
            }
            Ok(Self {
                fd: AsyncFd::register(owned)?,
            })
        }
    }

    impl PacketIo for TunDevice {
        async fn recv(&self, buf: &mut [u8]) -> io::Result<usize> {
            loop {
                let mut guard = self.fd.readable().await?;
                let res = guard.try_io(|inner| {
                    // SAFETY: valid fd and buffer for the duration of the call.
                    let n = unsafe {
                        libc::read(inner.as_raw_fd(), buf.as_mut_ptr().cast(), buf.len())
                    };
                    if n < 0 {
                        Err(io::Error::last_os_error())
                    } else {
                        Ok(n as usize)
                    }
                });
                if let Ok(r) = res {
                    return r;
                }
            }
        }

        async fn send(&self, pkt: &[u8]) -> io::Result<()> {
            loop {
                let mut guard = self.fd.writable().await?;
                let res = guard.try_io(|inner| {
                    // SAFETY: valid fd and buffer for the duration of the call.
                    let n =
                        unsafe { libc::write(inner.as_raw_fd(), pkt.as_ptr().cast(), pkt.len()) };
                    if n < 0 {
                        Err(io::Error::last_os_error())
                    } else {
                        Ok(())
                    }
                });
                if let Ok(r) = res {
                    return r;
                }
            }
        }
    }
}

/// In-memory device for tests: push packets in, read replies out.
pub struct MemDevice {
    inbound: tokio::sync::Mutex<mpsc::UnboundedReceiver<Vec<u8>>>,
    outbound: mpsc::UnboundedSender<Vec<u8>>,
}

impl MemDevice {
    /// Returns the device plus (sender of packets from apps, receiver of packets to apps).
    pub fn new() -> (
        Self,
        mpsc::UnboundedSender<Vec<u8>>,
        mpsc::UnboundedReceiver<Vec<u8>>,
    ) {
        let (in_tx, in_rx) = mpsc::unbounded_channel();
        let (out_tx, out_rx) = mpsc::unbounded_channel();
        (
            Self {
                inbound: tokio::sync::Mutex::new(in_rx),
                outbound: out_tx,
            },
            in_tx,
            out_rx,
        )
    }
}

impl PacketIo for MemDevice {
    async fn recv(&self, buf: &mut [u8]) -> io::Result<usize> {
        let pkt = self
            .inbound
            .lock()
            .await
            .recv()
            .await
            .ok_or(io::ErrorKind::BrokenPipe)?;
        let n = pkt.len().min(buf.len());
        buf[..n].copy_from_slice(&pkt[..n]);
        Ok(n)
    }

    async fn send(&self, pkt: &[u8]) -> io::Result<()> {
        self.outbound
            .send(pkt.to_vec())
            .map_err(|_| io::Error::from(io::ErrorKind::BrokenPipe))
    }
}

/// Feeds packets to the userspace TCP/IP stack and collects what it sends.
pub struct ChanDevice {
    rx: mpsc::UnboundedReceiver<Vec<u8>>,
    tx: mpsc::UnboundedSender<Vec<u8>>,
}

impl ChanDevice {
    /// Returns the device, a sender for packets going into the stack, and a
    /// receiver for packets the stack sends back towards apps.
    pub fn new() -> (
        Self,
        mpsc::UnboundedSender<Vec<u8>>,
        mpsc::UnboundedReceiver<Vec<u8>>,
    ) {
        let (in_tx, in_rx) = mpsc::unbounded_channel();
        let (out_tx, out_rx) = mpsc::unbounded_channel();
        (
            Self {
                rx: in_rx,
                tx: out_tx,
            },
            in_tx,
            out_rx,
        )
    }
}

impl AsyncRead for ChanDevice {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        let pkt = match self.rx.poll_recv(cx) {
            Poll::Ready(Some(p)) => p,
            Poll::Ready(None) => return Poll::Ready(Ok(())),
            Poll::Pending => return Poll::Pending,
        };
        if pkt.len() > buf.remaining() {
            // Too big for this read: drop it, as a real interface would.
            return Poll::Ready(Ok(()));
        }
        buf.put_slice(&pkt);
        Poll::Ready(Ok(()))
    }
}

impl AsyncWrite for ChanDevice {
    fn poll_write(
        self: Pin<&mut Self>,
        _cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        match self.tx.send(buf.to_vec()) {
            Ok(()) => Poll::Ready(Ok(buf.len())),
            Err(_) => Poll::Ready(Err(io::ErrorKind::BrokenPipe.into())),
        }
    }

    fn poll_flush(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }

    fn poll_shutdown(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }
}
