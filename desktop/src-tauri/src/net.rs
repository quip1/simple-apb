// SPDX-License-Identifier: AGPL-3.0-or-later
//! Calls to the server's API (docs/API.md). The app's own code decides what to
//! call and when; this only carries the request, so the web view needs no
//! cross-origin access to the server.

use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::time::Duration;

/// A server that doesn't answer within 5 seconds counts as unreachable
/// (ADR-0071: that's when the app goes offline by itself).
pub const CONNECT_TIMEOUT: Duration = Duration::from_secs(5);

/// API calls: a server that connects but then says nothing for 10 seconds
/// (hung, or a network that drops packets) counts as not answering too.
pub fn api_client() -> reqwest::Client {
    reqwest::Client::builder()
        .connect_timeout(CONNECT_TIMEOUT)
        .read_timeout(Duration::from_secs(10))
        .timeout(Duration::from_secs(30))
        .user_agent(concat!("SimpleAPB-desktop/", env!("CARGO_PKG_VERSION")))
        .build()
        .expect("http client")
}

/// For long transfers (streams and downloads): no overall limit, but a
/// connection that goes quiet for a minute is given up.
pub fn transfer_client() -> reqwest::Client {
    reqwest::Client::builder()
        .connect_timeout(CONNECT_TIMEOUT)
        .read_timeout(Duration::from_secs(60))
        .user_agent(concat!("SimpleAPB-desktop/", env!("CARGO_PKG_VERSION")))
        .build()
        .expect("http client")
}

#[derive(Deserialize)]
pub struct HttpRequest {
    /// "http://host:port", as normalized by the app.
    pub server: String,
    pub token: Option<String>,
    pub method: String,
    /// "/api/...".
    pub path: String,
    pub body: Option<Value>,
}

/// How a call failed: the network (no answer), or the server's error code.
#[derive(Serialize, Debug, PartialEq)]
#[serde(tag = "kind", rename_all = "lowercase")]
pub enum HttpError {
    Network {
        message: String,
    },
    Api {
        status: u16,
        code: String,
        message: String,
    },
}

#[derive(Deserialize, Default)]
struct ErrorBody {
    #[serde(default)]
    error: ErrorDetail,
}

#[derive(Deserialize, Default)]
struct ErrorDetail {
    #[serde(default)]
    code: String,
    #[serde(default)]
    message: String,
}

pub async fn call(client: &reqwest::Client, req: HttpRequest) -> Result<Value, HttpError> {
    if !req.path.starts_with("/api/") {
        return Err(HttpError::Network {
            message: "bad path".into(),
        });
    }
    let method =
        reqwest::Method::from_bytes(req.method.as_bytes()).map_err(|_| HttpError::Network {
            message: "bad method".into(),
        })?;
    let mut rb = client.request(method, format!("{}{}", req.server, req.path));
    if let Some(t) = &req.token {
        rb = rb.bearer_auth(t);
    }
    if let Some(b) = &req.body {
        rb = rb.json(b);
    }
    let resp = rb.send().await.map_err(|e| HttpError::Network {
        message: describe(&e),
    })?;
    let status = resp.status();
    let bytes = resp.bytes().await.map_err(|e| HttpError::Network {
        message: describe(&e),
    })?;
    decode(status.as_u16(), &bytes)
}

/// The answer's JSON, or the server's error as an [HttpError::Api]. A body
/// that isn't JSON means something other than a Simple APB server answered.
pub fn decode(status: u16, body: &[u8]) -> Result<Value, HttpError> {
    if !(200..300).contains(&status) {
        let e: ErrorBody = serde_json::from_slice(body).unwrap_or_default();
        return Err(HttpError::Api {
            status,
            code: if e.error.code.is_empty() {
                format!("http_{status}")
            } else {
                e.error.code
            },
            message: if e.error.message.is_empty() {
                format!("HTTP {status}")
            } else {
                e.error.message
            },
        });
    }
    if body.is_empty() {
        return Ok(Value::Null);
    }
    serde_json::from_slice(body).map_err(|_| HttpError::Api {
        status,
        code: "not_a_server".into(),
        message: "the answer wasn't JSON".into(),
    })
}

fn describe(e: &reqwest::Error) -> String {
    if e.is_timeout() {
        "timed out".into()
    } else if e.is_connect() {
        "can't connect".into()
    } else {
        e.to_string()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes_errors_and_bodies() {
        assert_eq!(decode(204, b"").unwrap(), Value::Null);
        assert_eq!(decode(200, br#"{"ok":true}"#).unwrap()["ok"], true);
        assert_eq!(
            decode(401, br#"{"error":{"code":"unauthorized","message":"m"}}"#).unwrap_err(),
            HttpError::Api {
                status: 401,
                code: "unauthorized".into(),
                message: "m".into()
            }
        );
        match decode(502, b"<html>").unwrap_err() {
            HttpError::Api { code, .. } => assert_eq!(code, "http_502"),
            e => panic!("{e:?}"),
        }
        match decode(200, b"<html>").unwrap_err() {
            HttpError::Api { code, .. } => assert_eq!(code, "not_a_server"),
            e => panic!("{e:?}"),
        }
    }
}
