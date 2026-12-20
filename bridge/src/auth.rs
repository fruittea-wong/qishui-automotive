use crate::{reply, Bridge};
use libresoda::model::{QRLoginResult, QRLoginStatus};
use qrcode::{Color, QrCode};
use serde_json::{json, Value};
use std::env;
use std::io::Read;
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};
use tiny_http::{Method, Request};
use url::Url;

#[derive(Default)]
pub struct Auth {
    qr: Option<String>,
    sms: Option<SmsChallenge>,
    sms_sent: Option<Instant>,
    qr_started: Option<Instant>,
}

struct SmsChallenge {
    id: String,
    created: Instant,
    attempts: u8,
}

pub struct SmsProvider {
    endpoint: String,
    token: String,
}

impl SmsProvider {
    pub fn configured() -> Option<Self> {
        let endpoint = env::var("QISHUI_SMS_PROVIDER_URL").ok()?;
        let url = Url::parse(&endpoint).ok()?;
        if url.scheme() != "https"
            || url.host().is_none()
            || !url.username().is_empty()
            || url.password().is_some()
            || url.query().is_some()
            || url.fragment().is_some()
        {
            return None;
        }
        let token = env::var("QISHUI_SMS_PROVIDER_TOKEN").ok()?;
        if token.len() < 16 || !token.bytes().all(|byte| byte.is_ascii_graphic()) {
            return None;
        }
        Some(Self {
            endpoint: endpoint.trim_end_matches('/').to_owned(),
            token,
        })
    }

    fn call(&self, path: &str, body: Value) -> Option<Value> {
        let response = ureq::AgentBuilder::new()
            .redirects(0)
            .timeout(Duration::from_secs(12))
            .build()
            .post(&format!("{}{path}", self.endpoint))
            .set("Authorization", &format!("Bearer {}", self.token))
            .set("Content-Type", "application/json")
            .send_string(&body.to_string())
            .ok()?;
        let mut bytes = Vec::new();
        response
            .into_reader()
            .take(8193)
            .read_to_end(&mut bytes)
            .ok()?;
        if bytes.len() > 8192 {
            return None;
        }
        serde_json::from_slice(&bytes).ok()
    }
}

impl Bridge {
    pub fn account(&self, request: Request) {
        reply(
            request,
            200,
            json!({
                "logged_in": !self.soda.cookie().trim().is_empty(),
                "sms_available": self.sms_provider.is_some(),
                "search_available": self.can_search
            }),
        );
    }

    pub fn auth(&self, mut request: Request, path: &str) {
        if request.method() != &Method::Post {
            return reply(request, 405, json!({"error":"method"}));
        }
        let mut bytes = Vec::new();
        if request
            .as_reader()
            .take(4097)
            .read_to_end(&mut bytes)
            .is_err()
            || bytes.len() > 4096
        {
            return reply(request, 400, json!({"error":"body"}));
        }
        let Ok(body) = serde_json::from_slice::<Value>(&bytes) else {
            return reply(request, 400, json!({"error":"body"}));
        };
        let Ok(mut auth) = self.auth.try_lock() else {
            return reply(request, 429, json!({"error":"auth_busy"}));
        };
        let (status, response) = match path {
            "/v1/auth/qr/start" => self.start_qr(&mut auth),
            "/v1/auth/qr/poll" => self.poll_qr(&mut auth, text(&body, "token")),
            "/v1/auth/qr/verify-host" => {
                let token = text(&body, "token");
                if auth.qr.as_deref() == Some(token) && self.soda.open_second_verify(token).is_ok()
                {
                    (200, json!({"status":"host_browser"}))
                } else {
                    (503, json!({"error":"host_browser"}))
                }
            }
            "/v1/auth/sms/send" => self.send_sms(&mut auth, text(&body, "phone")),
            "/v1/auth/sms/verify" => self.verify_sms(&mut auth, text(&body, "code")),
            "/v1/auth/logout" => {
                self.replace_session("");
                auth.qr = None;
                auth.sms = None;
                eprintln!("[auth] logout");
                (200, json!({"status":"logged_out"}))
            }
            _ => (404, json!({"error":"unknown_auth_route"})),
        };
        reply(request, status, response);
    }

    fn start_qr(&self, auth: &mut Auth) -> (u16, Value) {
        if auth
            .qr_started
            .is_some_and(|started| started.elapsed() < Duration::from_secs(5))
        {
            return (429, json!({"error":"qr_limited"}));
        }
        auth.qr_started = Some(Instant::now());
        let Ok(qr) = self.soda.create_qr() else {
            return (503, json!({"error":"qr_upstream"}));
        };
        let Ok(code) = QrCode::new(qr.scan_url.as_bytes()) else {
            return (502, json!({"error":"qr_render"}));
        };
        let width = code.width();
        if width > 121 || qr.token.is_empty() {
            return (502, json!({"error":"qr_render"}));
        }
        let rows = code
            .to_colors()
            .chunks(width)
            .map(|row| {
                row.iter()
                    .map(|cell| if *cell == Color::Dark { '1' } else { '0' })
                    .collect::<String>()
            })
            .collect::<Vec<_>>();
        auth.qr = Some(qr.token.clone());
        (200, json!({"token":qr.token,"matrix":rows,"poll_ms":3000}))
    }

    fn poll_qr(&self, auth: &mut Auth, token: &str) -> (u16, Value) {
        if auth.qr.as_deref() != Some(token) {
            return (200, json!({"status":"expired"}));
        }
        let result = match self.soda.check_qr(token) {
            Ok(result) => result,
            Err(libresoda::SodaError::NotFound(_)) => {
                auth.qr = None;
                eprintln!("[auth] qr expired (not_found)");
                return (200, json!({"status":"expired"}));
            }
            Err(_) => {
                eprintln!("[auth] qr poll upstream error");
                return (503, json!({"error":"qr_upstream"}));
            }
        };
        let mut status = classify_qr_result(&result);
        if result.status == QRLoginStatus::Success {
            self.replace_session(&result.cookie);
            auth.qr = None;
            auth.sms = None;
            if self.soda.cookie().trim().is_empty() {
                status = "failed";
            }
            eprintln!("[auth] qr finished status={status}");
        } else if matches!(status, "expired" | "failed" | "canceled") {
            auth.qr = None;
            eprintln!("[auth] qr ended status={status}");
        }
        let mut body = json!({"status": status});
        if let Some(poll_ms) = qr_cooldown_ms(&result) {
            body["poll_ms"] = json!(poll_ms);
            eprintln!("[auth] qr rate limited poll_ms={poll_ms}");
        }
        (200, body)
    }

    fn send_sms(&self, auth: &mut Auth, phone: &str) -> (u16, Value) {
        let Some(provider) = &self.sms_provider else {
            return (501, json!({"error":"sms_unavailable"}));
        };
        let now = Instant::now();
        let res = send_sms_with(auth, phone, now, |payload| provider.call("/send", payload));
        eprintln!("[auth] sms send status={}", res.0);
        res
    }

    fn verify_sms(&self, auth: &mut Auth, code: &str) -> (u16, Value) {
        let Some(provider) = &self.sms_provider else {
            return (501, json!({"error":"sms_unavailable"}));
        };
        let now = Instant::now();
        let (status, body, cookie) =
            verify_sms_with(auth, code, now, |payload| provider.call("/verify", payload));
        if let Some(cookie) = cookie {
            self.replace_session(&cookie);
        }
        eprintln!("[auth] sms verify status={status}");
        (status, body)
    }

    fn replace_session(&self, cookie: &str) {
        let mut cache = self.cache.lock().unwrap();
        self.session_epoch.fetch_add(1, Ordering::SeqCst);
        self.soda.set_cookie(cookie);
        cache.clear();
    }
}

fn classify_qr_result(result: &QRLoginResult) -> &'static str {
    if result
        .extra
        .get("need_second_verify")
        .is_some_and(|flag| flag == "true")
    {
        return "verify_host";
    }
    if result
        .extra
        .get("raw_status")
        .is_some_and(|raw| matches!(raw.as_str(), "refused" | "canceled" | "cancelled"))
    {
        return "canceled";
    }
    result.status.as_str()
}

fn qr_cooldown_ms(result: &QRLoginResult) -> Option<u64> {
    if result
        .extra
        .get("rate_limited")
        .is_some_and(|flag| flag == "true")
    {
        let requested = result
            .extra
            .get("retry_after_ms")
            .and_then(|v| v.parse::<u64>().ok())
            .unwrap_or(15_000);
        return Some(requested.clamp(5_000, 60_000));
    }
    None
}

fn send_sms_with(
    auth: &mut Auth,
    phone: &str,
    now: Instant,
    call: impl FnOnce(Value) -> Option<Value>,
) -> (u16, Value) {
    let number = phone.strip_prefix("+86").unwrap_or("");
    if number.len() != 11
        || !number.starts_with('1')
        || !number.bytes().all(|byte| byte.is_ascii_digit())
    {
        return (400, json!({"error":"phone"}));
    }
    if auth
        .sms_sent
        .is_some_and(|sent| now.saturating_duration_since(sent) < Duration::from_secs(60))
    {
        return (429, json!({"error":"sms_limited"}));
    }
    auth.sms_sent = Some(now);
    auth.sms = None;
    let Some(response) = call(json!({"phone":phone})) else {
        return (503, json!({"error":"sms_provider"}));
    };
    let id = text(&response, "challenge");
    if id.is_empty() || id.len() > 256 {
        return (502, json!({"error":"sms_provider"}));
    }
    auth.sms = Some(SmsChallenge {
        id: id.to_owned(),
        created: now,
        attempts: 0,
    });
    (200, json!({"status":"sent","retry_after":60}))
}

fn verify_sms_with(
    auth: &mut Auth,
    code: &str,
    now: Instant,
    call: impl FnOnce(Value) -> Option<Value>,
) -> (u16, Value, Option<String>) {
    let Some(challenge) = &mut auth.sms else {
        return (400, json!({"error":"sms_expired"}), None);
    };
    if now.saturating_duration_since(challenge.created) > Duration::from_secs(300)
        || challenge.attempts >= 5
    {
        auth.sms = None;
        return (400, json!({"error":"sms_expired"}), None);
    }
    if code.len() != 6 || !code.bytes().all(|b| b.is_ascii_digit()) {
        return (400, json!({"error":"code"}), None);
    }
    challenge.attempts += 1;
    let Some(response) = call(json!({"challenge":challenge.id, "code":code})) else {
        return (503, json!({"error":"sms_provider"}), None);
    };
    let cookie = text(&response, "cookie");
    if !valid_session_cookie(cookie) {
        return (400, json!({"error":"code_rejected"}), None);
    }
    let accepted = cookie.to_owned();
    auth.sms = None;
    auth.qr = None;
    (200, json!({"status":"success"}), Some(accepted))
}

fn text<'a>(value: &'a Value, key: &str) -> &'a str {
    value.get(key).and_then(Value::as_str).unwrap_or("")
}

fn valid_session_cookie(cookie: &str) -> bool {
    !cookie.is_empty()
        && cookie.len() <= 4096
        && cookie.bytes().all(|b| b == b' ' || b.is_ascii_graphic())
        && cookie.split(';').any(|part| {
            part.trim().split_once('=').is_some_and(|(key, value)| {
                matches!(key, "sessionid" | "sessionid_ss" | "sid_tt" | "sid_guard")
                    && !value.is_empty()
            })
        })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn session_cookie_validation() {
        assert!(valid_session_cookie("sessionid=abc123; path=/"));
        assert!(valid_session_cookie("foo=1; sid_tt=xyz"));
        assert!(!valid_session_cookie(""));
        assert!(!valid_session_cookie("sessionid="));
        assert!(!valid_session_cookie("foo=bar"));
        assert!(!valid_session_cookie("sessionid=abc\r\n"));
        let too_long = format!("sessionid={}", "a".repeat(4100));
        assert!(!valid_session_cookie(&too_long));
    }

    #[test]
    fn sms_send_contract_validation_and_cooldown() {
        let mut auth = Auth::default();
        let t0 = Instant::now();
        assert_eq!(send_sms_with(&mut auth, "13800138000", t0, |_| None).0, 400);
        assert_eq!(
            send_sms_with(&mut auth, "+8623800138000", t0, |_| None).0,
            400
        );
        assert_eq!(
            send_sms_with(&mut auth, "+8613800138000", t0, |_| None),
            (503, json!({"error":"sms_provider"}))
        );
        // Cooldown applies immediately after an attempt.
        assert_eq!(
            send_sms_with(
                &mut auth,
                "+8613800138000",
                t0 + Duration::from_secs(30),
                |_| Some(json!({"challenge":"c1"}))
            ),
            (429, json!({"error":"sms_limited"}))
        );
        let t1 = t0 + Duration::from_secs(61);
        assert_eq!(
            send_sms_with(&mut auth, "+8613800138000", t1, |_| Some(json!({}))),
            (502, json!({"error":"sms_provider"}))
        );
        let t2 = t1 + Duration::from_secs(61);
        assert_eq!(
            send_sms_with(&mut auth, "+8613800138000", t2, |_| Some(
                json!({"challenge":"chal-1"})
            )),
            (200, json!({"status":"sent","retry_after":60}))
        );
        assert!(auth.sms.is_some());
    }

    #[test]
    fn sms_verify_contract_limits_expiry_and_cookie() {
        let mut auth = Auth::default();
        let t0 = Instant::now();
        assert_eq!(verify_sms_with(&mut auth, "123456", t0, |_| None).0, 400);
        send_sms_with(&mut auth, "+8613800138000", t0, |_| {
            Some(json!({"challenge":"c-ok"}))
        });
        // Bad code format does not burn attempt counter.
        let (st, body, _) = verify_sms_with(&mut auth, "12ab56", t0, |_| None);
        assert_eq!((st, body), (400, json!({"error":"code"})));
        // 5 rejected attempts exhaust challenge.
        for _ in 0..5 {
            let (st, body, ck) =
                verify_sms_with(&mut auth, "000000", t0, |_| Some(json!({"cookie":"bad"})));
            assert_eq!(
                (st, body, ck),
                (400, json!({"error":"code_rejected"}), None)
            );
        }
        let (st, body, _) = verify_sms_with(&mut auth, "000000", t0, |_| None);
        assert_eq!((st, body), (400, json!({"error":"sms_expired"})));

        // Expiry after 5 minutes.
        let t1 = t0 + Duration::from_secs(61);
        send_sms_with(&mut auth, "+8613800138000", t1, |_| {
            Some(json!({"challenge":"c-exp"}))
        });
        let (st, body, _) =
            verify_sms_with(&mut auth, "123456", t1 + Duration::from_secs(301), |_| None);
        assert_eq!((st, body), (400, json!({"error":"sms_expired"})));

        // Valid cookie clears challenge & qr.
        auth.qr = Some("old-qr".into());
        let t2 = t1 + Duration::from_secs(61);
        send_sms_with(&mut auth, "+8613800138000", t2, |_| {
            Some(json!({"challenge":"c-good"}))
        });
        let (st, body, ck) = verify_sms_with(&mut auth, "246810", t2, |_| {
            Some(json!({"cookie":"sessionid=valid_demo_value"}))
        });
        assert_eq!(st, 200);
        assert_eq!(body, json!({"status":"success"}));
        assert_eq!(ck.as_deref(), Some("sessionid=valid_demo_value"));
        assert!(auth.sms.is_none());
        assert!(auth.qr.is_none());
    }

    #[test]
    fn qr_classification_and_cooldown() {
        let mut r = QRLoginResult {
            status: QRLoginStatus::Waiting,
            ..Default::default()
        };
        assert_eq!(classify_qr_result(&r), "waiting");
        assert_eq!(qr_cooldown_ms(&r), None);

        r.extra.insert("rate_limited".into(), "true".into());
        r.extra.insert("retry_after_ms".into(), "60000".into());
        assert_eq!(qr_cooldown_ms(&r), Some(60_000));
        r.extra.insert("retry_after_ms".into(), "100".into());
        assert_eq!(qr_cooldown_ms(&r), Some(5_000));

        r.extra.insert("raw_status".into(), "refused".into());
        assert_eq!(classify_qr_result(&r), "canceled");

        r.extra.insert("need_second_verify".into(), "true".into());
        assert_eq!(classify_qr_result(&r), "verify_host");
    }
}
