//! Link cleaning: strips tracking parameters and unwraps redirect links
//! (debouncing), so a shared or opened link goes straight to the real page
//! without telling anyone where it came from.

use url::Url;

/// Parameters removed from every URL.
const TRACKING_PARAMS: &[&str] = &[
    "fbclid",
    "gclid",
    "gclsrc",
    "dclid",
    "gbraid",
    "wbraid",
    "msclkid",
    "yclid",
    "twclid",
    "ttclid",
    "li_fat_id",
    "igshid",
    "igsh",
    "mc_cid",
    "mc_eid",
    "_hsenc",
    "_hsmi",
    "__hssc",
    "__hstc",
    "__hsfp",
    "hsctatracking",
    "mkt_tok",
    "oly_anon_id",
    "oly_enc_id",
    "vero_id",
    "vero_conv",
    "rb_clickid",
    "s_cid",
    "wickedid",
    "epik",
    "_openstat",
    "ga_source",
    "ga_medium",
    "ga_term",
    "ga_content",
    "ga_campaign",
    "ga_place",
    "srsltid",
    "_ga",
    "_gl",
    "ef_id",
    "irclickid",
    "cvid",
    "ocid",
    "sc_cid",
    "spm",
    "scm",
];

/// Parameter name prefixes removed from every URL.
const TRACKING_PREFIXES: &[&str] = &["utm_", "pk_", "mtm_", "hmb_", "ns_", "stm_"];

/// Parameters that are only tracking on particular sites.
const SITE_PARAMS: &[(&str, &[&str])] = &[
    ("youtube.com", &["si", "feature", "pp"]),
    ("youtu.be", &["si", "feature"]),
    ("open.spotify.com", &["si", "context"]),
    ("twitter.com", &["s", "t", "ref_src", "ref_url"]),
    ("x.com", &["s", "t", "ref_src", "ref_url"]),
    ("instagram.com", &["igshid", "igsh", "img_index"]),
    (
        "amazon.com",
        &[
            "ref",
            "ref_",
            "pf_rd_r",
            "pf_rd_p",
            "pd_rd_r",
            "pd_rd_w",
            "pd_rd_wg",
            "psc",
            "content-id",
            "crid",
            "sprefix",
        ],
    ),
    (
        "amazon.co.uk",
        &[
            "ref",
            "ref_",
            "pf_rd_r",
            "pf_rd_p",
            "pd_rd_r",
            "pd_rd_w",
            "pd_rd_wg",
            "psc",
            "content-id",
            "crid",
            "sprefix",
        ],
    ),
    ("reddit.com", &["share_id", "utm_name", "rdt"]),
    (
        "tiktok.com",
        &["_r", "_t", "is_from_webapp", "sender_device"],
    ),
    ("linkedin.com", &["trk", "trackingId", "lipi", "refId"]),
    ("facebook.com", &["mibextid", "rdid", "share_url"]),
];

/// Redirect wrappers: (host suffix, path prefix, parameter holding the real URL).
const REDIRECTS: &[(&str, &str, &str)] = &[
    ("google.com", "/url", "q"),
    ("google.com", "/url", "url"),
    ("l.facebook.com", "/l.php", "u"),
    ("lm.facebook.com", "/l.php", "u"),
    ("l.instagram.com", "/", "u"),
    ("out.reddit.com", "/", "url"),
    ("youtube.com", "/redirect", "q"),
    ("t.umblr.com", "/redirect", "z"),
    ("away.vk.com", "/away.php", "to"),
    ("steamcommunity.com", "/linkfilter/", "url"),
    ("disq.us", "/", "url"),
    ("href.li", "/", ""),
    ("slack-redir.net", "/link", "url"),
    ("click.linksynergy.com", "/", "murl"),
    ("go.redirectingat.com", "/", "url"),
    ("deeplink.awin1.com", "/", "ued"),
    ("awin1.com", "/cread.php", "ued"),
];

fn host_matches(host: &str, suffix: &str) -> bool {
    host == suffix || host.ends_with(&format!(".{suffix}"))
}

fn is_tracking(host: &str, name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    if TRACKING_PARAMS.contains(&lower.as_str())
        || TRACKING_PREFIXES.iter().any(|p| lower.starts_with(p))
    {
        return true;
    }
    SITE_PARAMS
        .iter()
        .any(|(site, params)| host_matches(host, site) && params.contains(&name))
}

fn unwrap_redirect(url: &Url) -> Option<Url> {
    let host = url.host_str()?;
    for (suffix, path, param) in REDIRECTS {
        if !host_matches(host, suffix) || !url.path().starts_with(path) {
            continue;
        }
        if param.is_empty() {
            // href.li style: the target follows the "?".
            let target = url.query()?;
            return Url::parse(target).ok();
        }
        let target = url
            .query_pairs()
            .find(|(k, _)| k == param)
            .map(|(_, v)| v.into_owned())?;
        if let Ok(t) = Url::parse(&target) {
            if matches!(t.scheme(), "http" | "https") {
                return Some(t);
            }
        }
    }
    None
}

/// Returns the cleaned URL, or the input unchanged if it isn't a web URL.
pub fn clean_url(input: &str) -> String {
    let Ok(mut url) = Url::parse(input.trim()) else {
        return input.to_string();
    };
    if !matches!(url.scheme(), "http" | "https") {
        return input.to_string();
    }
    // Follow nested wrappers, but not forever.
    for _ in 0..5 {
        match unwrap_redirect(&url) {
            Some(next) => url = next,
            None => break,
        }
    }
    let host = url.host_str().unwrap_or("").to_ascii_lowercase();
    let kept: Vec<(String, String)> = url
        .query_pairs()
        .filter(|(k, _)| !is_tracking(&host, k))
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();
    if kept.is_empty() {
        url.set_query(None);
    } else if kept.len() != url.query_pairs().count() {
        url.query_pairs_mut().clear().extend_pairs(kept);
    }
    // Fragments used purely for tracking.
    if url.fragment().is_some_and(|f| f.starts_with("utm_")) {
        url.set_fragment(None);
    }
    url.to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strips_params() {
        assert_eq!(
            clean_url("https://example.com/a?utm_source=x&id=5&fbclid=abc"),
            "https://example.com/a?id=5"
        );
        assert_eq!(
            clean_url("https://example.com/?gclid=1"),
            "https://example.com/"
        );
        assert_eq!(
            clean_url("https://youtu.be/dQw4w9WgXcQ?si=TRACK"),
            "https://youtu.be/dQw4w9WgXcQ"
        );
        assert_eq!(
            clean_url("https://www.youtube.com/watch?v=abc&si=x&t=42"),
            "https://www.youtube.com/watch?v=abc&t=42"
        );
        // `s` is only tracking on Twitter/X.
        assert_eq!(
            clean_url("https://shop.com/?s=shoes"),
            "https://shop.com/?s=shoes"
        );
        assert_eq!(
            clean_url("https://x.com/u/status/1?s=20&t=abc"),
            "https://x.com/u/status/1"
        );
    }

    #[test]
    fn unwraps_redirects() {
        assert_eq!(
            clean_url("https://www.google.com/url?q=https%3A%2F%2Fnews.site%2Fstory%3Futm_medium%3Demail&sa=D"),
            "https://news.site/story"
        );
        assert_eq!(
            clean_url("https://l.facebook.com/l.php?u=https%3A%2F%2Fblog.example%2Fpost&h=AT0"),
            "https://blog.example/post"
        );
    }

    #[test]
    fn leaves_other_things_alone() {
        assert_eq!(clean_url("not a url"), "not a url");
        assert_eq!(clean_url("mailto:a@b.com"), "mailto:a@b.com");
        // A redirect to javascript: is not followed.
        let js = "https://www.google.com/url?q=javascript:alert(1)";
        assert_eq!(clean_url(js), js);
    }
}
