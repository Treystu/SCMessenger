// WebSocket Transport Implementation
//
// Provides WebSocket fallback transport for relay connectivity when
// UDP/TCP connections are blocked by carrier-level port filtering.
// Uses tokio-tungstenite for WebSocket client implementation.

use crate::transport::internet::InternetTransportError;
use futures::{SinkExt, StreamExt};
use libp2p::Multiaddr;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio_tungstenite::{
    client_async, client_async_tls_with_config, connect_async, tungstenite::client::IntoClientRequest,
    MaybeTlsStream,
};
use tracing::{debug, info, warn};

/// WebSocket transport error types
#[derive(Debug, Clone, thiserror::Error)]
pub enum WebSocketTransportError {
    #[error("Invalid WebSocket URL: {0}")]
    InvalidUrl(String),
    #[error("Connection failed: {0}")]
    ConnectionFailed(String),
    #[error("WebSocket handshake failed: {0}")]
    HandshakeFailed(String),
    #[error("Send failed: {0}")]
    SendFailed(String),
    #[error("Receive failed: {0}")]
    ReceiveFailed(String),
    #[error("Timeout: {0}")]
    Timeout(String),
    #[error("Proxy failed: {0}")]
    ProxyFailed(String),
}

/// WebSocket transport for relay connectivity
pub struct WebSocketTransport {
    /// WebSocket stream for communication
    inner: Option<
        tokio_tungstenite::WebSocketStream<
            tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>,
        >,
    >,
    /// WebSocket URL
    url: String,
    /// Connection timeout
    connect_timeout: Duration,
    /// Forward proxy to tunnel through, if any (#623 Path A). `None` falls
    /// back to the environment on every connect attempt.
    proxy: Option<ProxySpec>,
}

impl WebSocketTransport {
    /// Create a new WebSocket transport
    pub fn new(url: String, connect_timeout: Duration) -> Self {
        Self {
            inner: None,
            url,
            connect_timeout,
            proxy: None,
        }
    }

    /// Dial through a specific forward proxy instead of the environment.
    pub fn with_proxy(mut self, proxy: Option<ProxySpec>) -> Self {
        self.proxy = proxy;
        self
    }

    /// Create WebSocket transport from Multiaddr
    pub fn from_multiaddr(addr: &Multiaddr) -> Result<Self, WebSocketTransportError> {
        // Convert Multiaddr to WebSocket URL
        let url = multiaddr_to_websocket_url(addr)?;
        Ok(Self::new(url, Duration::from_secs(10)))
    }

    /// Connect to WebSocket endpoint
    ///
    /// With a forward proxy configured (#623), the socket is tunnelled with
    /// `CONNECT` first and the WebSocket handshake runs over the tunnel; `wss://`
    /// still gets its TLS handshake to the target, so the proxy only sees the
    /// `CONNECT host:port` line and never the plaintext session.
    pub async fn connect(&mut self) -> Result<(), WebSocketTransportError> {
        info!("Connecting to WebSocket relay: {}", self.url);

        // Create client request
        let request = self
            .url
            .clone()
            .into_client_request()
            .map_err(|e| WebSocketTransportError::InvalidUrl(e.to_string()))?;

        let target = parse_ws_url(&self.url)
            .ok_or_else(|| WebSocketTransportError::InvalidUrl(self.url.clone()))?;
        let proxy = self.proxy.clone().or_else(proxy_from_env);

        match proxy {
            Some(proxy) => {
                debug!(
                    "[WS-PROXY] tunnelling {} via http proxy {}:{}",
                    target.authority(),
                    proxy.host,
                    proxy.port
                );
                let tcp = tunnel_connect(&proxy, &target, self.connect_timeout).await?;
                if target.tls {
                    let (ws_stream, response) = tokio::time::timeout(
                        self.connect_timeout,
                        client_async_tls_with_config(request, tcp, None, None),
                    )
                    .await
                    .map_err(|_| {
                        WebSocketTransportError::Timeout(
                            "WebSocket tunnel TLS handshake timeout".to_string(),
                        )
                    })?
                    .map_err(|e| WebSocketTransportError::HandshakeFailed(e.to_string()))?;
                    debug!("WebSocket tunnel established: {:?}", response);
                    self.inner = Some(ws_stream);
                } else {
                    let (ws_stream, response) = tokio::time::timeout(
                        self.connect_timeout,
                        client_async(request, MaybeTlsStream::Plain(tcp)),
                    )
                    .await
                    .map_err(|_| {
                        WebSocketTransportError::Timeout(
                            "WebSocket tunnel handshake timeout".to_string(),
                        )
                    })?
                    .map_err(|e| WebSocketTransportError::HandshakeFailed(e.to_string()))?;
                    debug!("WebSocket tunnel established: {:?}", response);
                    self.inner = Some(ws_stream);
                }
            }
            None => {
                // Apply connection timeout
                let (ws_stream, response) =
                    tokio::time::timeout(self.connect_timeout, connect_async(request))
                        .await
                        .map_err(|_| {
                            WebSocketTransportError::Timeout(
                                "WebSocket connection timeout".to_string(),
                            )
                        })?
                        .map_err(|e| WebSocketTransportError::ConnectionFailed(e.to_string()))?;

                debug!("WebSocket connection established: {:?}", response);
                self.inner = Some(ws_stream);
            }
        }

        info!("WebSocket transport connected to {}", self.url);

        Ok(())
    }

    /// Send data over WebSocket
    pub async fn send(&mut self, data: Vec<u8>) -> Result<(), WebSocketTransportError> {
        if let Some(ref mut ws_stream) = self.inner {
            let msg = tokio_tungstenite::tungstenite::Message::Binary(data);

            tokio::time::timeout(Duration::from_secs(5), ws_stream.send(msg))
                .await
                .map_err(|_| {
                    WebSocketTransportError::Timeout("WebSocket send timeout".to_string())
                })?
                .map_err(|e| WebSocketTransportError::SendFailed(e.to_string()))
        } else {
            Err(WebSocketTransportError::ConnectionFailed(
                "Not connected".to_string(),
            ))
        }
    }

    /// Receive data from WebSocket
    pub async fn recv(&mut self) -> Result<Vec<u8>, WebSocketTransportError> {
        if let Some(ref mut ws_stream) = self.inner {
            tokio::time::timeout(Duration::from_secs(5), ws_stream.next())
                .await
                .map_err(|_| {
                    WebSocketTransportError::Timeout("WebSocket receive timeout".to_string())
                })?
                .ok_or_else(|| {
                    WebSocketTransportError::ReceiveFailed("Connection closed".to_string())
                })?
                .map_err(|e| WebSocketTransportError::ReceiveFailed(e.to_string()))
                .and_then(|msg| match msg {
                    tokio_tungstenite::tungstenite::Message::Binary(data) => Ok(data),
                    tokio_tungstenite::tungstenite::Message::Text(text) => Ok(text.into_bytes()),
                    _ => Err(WebSocketTransportError::ReceiveFailed(
                        "Unsupported message type".to_string(),
                    )),
                })
        } else {
            Err(WebSocketTransportError::ConnectionFailed(
                "Not connected".to_string(),
            ))
        }
    }

    /// Close WebSocket connection
    pub async fn close(&mut self) -> Result<(), WebSocketTransportError> {
        if let Some(ref mut ws_stream) = self.inner {
            ws_stream
                .close(None)
                .await
                .map_err(|e| WebSocketTransportError::ConnectionFailed(e.to_string()))?;
            self.inner = None;
            info!("WebSocket transport closed");
        }
        Ok(())
    }

    /// Check if transport is connected
    pub fn is_connected(&self) -> bool {
        self.inner.is_some()
    }
}

/// Convert Multiaddr to WebSocket URL
fn multiaddr_to_websocket_url(addr: &Multiaddr) -> Result<String, WebSocketTransportError> {
    let mut host = None;
    let mut port = None;
    let mut is_websocket = false;

    for protocol in addr.iter() {
        match protocol {
            libp2p::multiaddr::Protocol::Ip4(ip) => {
                host = Some(ip.to_string());
            }
            libp2p::multiaddr::Protocol::Ip6(ip) => {
                host = Some(format!("[{}]", ip));
            }
            libp2p::multiaddr::Protocol::Dns(domain)
            | libp2p::multiaddr::Protocol::Dns4(domain)
            | libp2p::multiaddr::Protocol::Dns6(domain) => {
                host = Some(domain.to_string());
            }
            libp2p::multiaddr::Protocol::Tcp(p) => {
                port = Some(p);
            }
            libp2p::multiaddr::Protocol::Ws(_) => {
                is_websocket = true;
            }
            libp2p::multiaddr::Protocol::Wss(_) => {
                is_websocket = true;
            }
            _ => {
                // Ignore other protocols
            }
        }
    }

    if !is_websocket {
        return Err(WebSocketTransportError::InvalidUrl(
            "Not a WebSocket address".to_string(),
        ));
    }

    let host =
        host.ok_or_else(|| WebSocketTransportError::InvalidUrl("No host in address".to_string()))?;
    let port = port.unwrap_or(80);

    // Determine scheme based on port or presence of Wss protocol
    let scheme = if addr
        .iter()
        .any(|p| matches!(p, libp2p::multiaddr::Protocol::Wss(_)))
        || port == 443
    {
        "wss"
    } else {
        "ws"
    };

    Ok(format!("{}://{}:{}", scheme, host, port))
}

/// Enhanced error diagnostics for WebSocket connection failures
pub fn diagnose_websocket_error(
    error: WebSocketTransportError,
    relay_addr: &Multiaddr,
) -> InternetTransportError {
    match error {
        WebSocketTransportError::InvalidUrl(msg) => {
            warn!("Invalid WebSocket URL for relay {}: {}", relay_addr, msg);
            InternetTransportError::ConfigError(format!("Invalid WebSocket URL: {}", msg))
        }
        WebSocketTransportError::ConnectionFailed(msg) => {
            warn!(
                "WebSocket connection failed for relay {}: {}",
                relay_addr, msg
            );
            InternetTransportError::ConnectionFailed(format!(
                "WebSocket connection failed: {}",
                msg
            ))
        }
        WebSocketTransportError::HandshakeFailed(msg) => {
            warn!(
                "WebSocket handshake failed for relay {}: {}",
                relay_addr, msg
            );
            InternetTransportError::ConnectionFailed(format!("WebSocket handshake failed: {}", msg))
        }
        WebSocketTransportError::SendFailed(msg) => {
            warn!("WebSocket send failed for relay {}: {}", relay_addr, msg);
            InternetTransportError::ConnectionFailed(format!("WebSocket send failed: {}", msg))
        }
        WebSocketTransportError::ReceiveFailed(msg) => {
            warn!("WebSocket receive failed for relay {}: {}", relay_addr, msg);
            InternetTransportError::ConnectionFailed(format!("WebSocket receive failed: {}", msg))
        }
        WebSocketTransportError::Timeout(msg) => {
            warn!("WebSocket timeout for relay {}: {}", relay_addr, msg);
            InternetTransportError::ConnectionFailed(format!("WebSocket timeout: {}", msg))
        }
        WebSocketTransportError::ProxyFailed(msg) => {
            warn!("WebSocket proxy failed for relay {}: {}", relay_addr, msg);
            InternetTransportError::ConnectionFailed(format!("WebSocket proxy failed: {}", msg))
        }
    }
}

// ---------------------------------------------------------------------------
// Forward-proxy support (#623 Path A)
//
// A TLS-only sandbox drops raw sockets but lets `CONNECT` through, so the dial
// has to reach the relay through the proxy rather than around it. Only HTTP
// forward proxies are implemented: a `socks5://` or `https://` entry is
// reported and skipped instead of silently dialling direct, because a direct
// dial from a blocking sandbox looks like a working configuration and is not.
// ---------------------------------------------------------------------------

/// Largest `CONNECT` response head accepted before the tunnel is abandoned.
const MAX_CONNECT_HEAD_BYTES: usize = 8 * 1024;

/// Environment variables consulted, in precedence order.
const PROXY_ENV_VARS: [&str; 6] = [
    "HTTPS_PROXY",
    "https_proxy",
    "HTTP_PROXY",
    "http_proxy",
    "ALL_PROXY",
    "all_proxy",
];

/// A forward proxy the dialer can tunnel through with `CONNECT`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProxySpec {
    pub host: String,
    pub port: u16,
    /// `user:pass` exactly as configured, before base64 encoding.
    pub auth: Option<String>,
}

impl ProxySpec {
    /// `host:port`, with an IPv6 literal bracketed for the request line.
    fn authority(&self) -> String {
        authority_for(&self.host, self.port)
    }

    /// The `Proxy-Authorization` header line, including its CRLF.
    fn authorization_header(&self) -> Option<String> {
        use base64::Engine as _;
        self.auth.as_ref().map(|credentials| {
            let encoded = base64::engine::general_purpose::STANDARD.encode(credentials);
            format!("Proxy-Authorization: Basic {}\r\n", encoded)
        })
    }
}

/// Bracket an IPv6 literal so `host:port` stays unambiguous.
fn authority_for(host: &str, port: u16) -> String {
    if host.contains(':') && !host.starts_with('[') {
        format!("[{}]:{}", host, port)
    } else {
        format!("{}:{}", host, port)
    }
}

/// Parse `http://[user:pass@]host[:port]`.
///
/// A missing scheme is accepted (the environment commonly carries bare
/// `host:port`); a missing port defaults to 80.
fn parse_proxy_spec(raw: &str) -> std::result::Result<ProxySpec, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("empty value".to_string());
    }
    // The value is interpolated into a request head, so a control character
    // would be header injection rather than a bad address.
    if trimmed
        .chars()
        .any(|c| c.is_control() || c == ' ' || c == '\t')
    {
        return Err("control characters in proxy value".to_string());
    }
    let (scheme, rest) = match trimmed.split_once("://") {
        Some((scheme, rest)) => (scheme.to_ascii_lowercase(), rest),
        None => ("http".to_string(), trimmed),
    };
    if scheme != "http" {
        return Err(format!(
            "unsupported proxy scheme '{scheme}' (only http:// CONNECT is implemented)"
        ));
    }
    let rest = rest.trim_end_matches('/');
    let (authority, auth) = match rest.rsplit_once('@') {
        Some((auth, authority)) => {
            let auth = auth.trim();
            if auth.is_empty() {
                return Err("empty proxy credentials".to_string());
            }
            if !auth.contains(':') {
                return Err("proxy credentials must be user:pass".to_string());
            }
            (authority, Some(auth.to_string()))
        }
        None => (rest, None),
    };
    let (host, port) = if let Some(stripped) = authority.strip_prefix('[') {
        let (host, tail) = stripped
            .split_once(']')
            .ok_or_else(|| "unterminated IPv6 literal".to_string())?;
        let port = match tail.strip_prefix(':') {
            Some(port) => parse_proxy_port(port)?,
            None => 80,
        };
        (host.to_string(), port)
    } else {
        match authority.rsplit_once(':') {
            Some((host, port)) => (host.to_string(), parse_proxy_port(port)?),
            None => (authority.to_string(), 80),
        }
    };
    if host.is_empty() {
        return Err("missing proxy host".to_string());
    }
    Ok(ProxySpec { host, port, auth })
}

fn parse_proxy_port(raw: &str) -> std::result::Result<u16, String> {
    raw.parse::<u16>()
        .map_err(|_| format!("invalid proxy port '{raw}'"))
}

/// First parseable proxy in [`PROXY_ENV_VARS`] order.
fn proxy_from_lookup<F>(lookup: F) -> Option<ProxySpec>
where
    F: Fn(&str) -> Option<String>,
{
    for name in PROXY_ENV_VARS {
        let Some(raw) = lookup(name) else { continue };
        if raw.trim().is_empty() {
            continue;
        }
        match parse_proxy_spec(&raw) {
            Ok(spec) => return Some(spec),
            Err(reason) => warn!("[WS-PROXY] {name} ignored: {reason}"),
        }
    }
    None
}

fn proxy_from_env() -> Option<ProxySpec> {
    proxy_from_lookup(|name| std::env::var(name).ok())
}

/// The relay endpoint a WebSocket URL names.
#[derive(Debug, Clone, PartialEq, Eq)]
struct WsTarget {
    host: String,
    port: u16,
    tls: bool,
}

impl WsTarget {
    fn authority(&self) -> String {
        authority_for(&self.host, self.port)
    }
}

fn parse_ws_url(url: &str) -> Option<WsTarget> {
    let (scheme, rest) = url.split_once("://")?;
    let tls = match scheme.to_ascii_lowercase().as_str() {
        "ws" => false,
        "wss" => true,
        _ => return None,
    };
    let authority = rest
        .split(|c| c == '/' || c == '?' || c == '#')
        .next()?;
    let (host, port) = if let Some(stripped) = authority.strip_prefix('[') {
        let (host, tail) = stripped.split_once(']')?;
        let port = match tail.strip_prefix(':') {
            Some(port) => port.parse::<u16>().ok()?,
            None => if tls { 443 } else { 80 },
        };
        (host.to_string(), port)
    } else {
        match authority.rsplit_once(':') {
            Some((host, port)) => (host.to_string(), port.parse::<u16>().ok()?),
            None => (authority.to_string(), if tls { 443 } else { 80 }),
        }
    };
    if host.is_empty() {
        return None;
    }
    Some(WsTarget { host, port, tls })
}

fn build_connect_request(target_authority: &str, authorization: Option<&str>) -> String {
    let mut request = format!(
        "CONNECT {target_authority} HTTP/1.1\r\nHost: {target_authority}\r\nProxy-Connection: keep-alive\r\n"
    );
    if let Some(header) = authorization {
        request.push_str(header);
    }
    request.push_str("\r\n");
    request
}

/// Status code from the first line of a `CONNECT` response head.
fn parse_connect_status(head: &[u8]) -> Option<u16> {
    let text = std::str::from_utf8(head).ok()?;
    let status_line = text.lines().next()?;
    let mut parts = status_line.split_whitespace();
    let version = parts.next()?;
    if !version.starts_with("HTTP/") {
        return None;
    }
    parts.next()?.parse::<u16>().ok()
}

/// Open a TCP tunnel to `target` through `proxy` and return the tunnelled TCP.
///
async fn tunnel_connect(
    proxy: &ProxySpec,
    target: &WsTarget,
    timeout: Duration,
) -> std::result::Result<tokio::net::TcpStream, WebSocketTransportError> {
    let target_authority = target.authority();
    let request = build_connect_request(&target_authority, proxy.authorization_header().as_deref());

    let proxy_authority = proxy.authority();
    let mut stream = tokio::time::timeout(
        timeout,
        tokio::net::TcpStream::connect((proxy.host.as_str(), proxy.port)),
    )
    .await
    .map_err(|_| {
        WebSocketTransportError::Timeout(format!("proxy connect timeout ({proxy_authority})"))
    })?
    .map_err(|e| {
        WebSocketTransportError::ProxyFailed(format!("proxy connect {proxy_authority} failed: {e}"))
    })?;

    tokio::time::timeout(timeout, stream.write_all(request.as_bytes()))
        .await
        .map_err(|_| WebSocketTransportError::Timeout("proxy CONNECT write timeout".to_string()))?
        .map_err(|e| WebSocketTransportError::ProxyFailed(format!("CONNECT write failed: {e}")))?;

    let mut head = Vec::new();
    let mut buf = [0u8; 1024];
    loop {
        let read = tokio::time::timeout(timeout, stream.read(&mut buf))
            .await
            .map_err(|_| {
                WebSocketTransportError::Timeout("proxy CONNECT response timeout".to_string())
            })?
            .map_err(|e| WebSocketTransportError::ProxyFailed(format!("CONNECT read failed: {e}")))?;
        if read == 0 {
            return Err(WebSocketTransportError::ProxyFailed(
                "proxy closed the connection before answering CONNECT".to_string(),
            ));
        }
        head.extend_from_slice(&buf[..read]);
        if let Some(end) = head.windows(4).position(|w| w == &b"\r\n\r\n"[..]) {
            // A proxy that pipelined tunnel bytes before we spoke would be
            // impossible to replay on a bare TcpStream, so it is refused rather
            // than silently losing the relay's first bytes.
            if head.len() > end + 4 {
                return Err(WebSocketTransportError::ProxyFailed(
                    "proxy sent tunnel bytes before the tunnel was used".to_string(),
                ));
            }
            break;
        }
        if head.len() > MAX_CONNECT_HEAD_BYTES {
            return Err(WebSocketTransportError::ProxyFailed(
                "CONNECT response head exceeded 8 KiB".to_string(),
            ));
        }
    }

    let status = parse_connect_status(&head).ok_or_else(|| {
        WebSocketTransportError::ProxyFailed("malformed CONNECT response".to_string())
    })?;
    if !(200..300).contains(&status) {
        return Err(WebSocketTransportError::ProxyFailed(format!(
            "proxy refused CONNECT {target_authority}: status {status}"
        )));
    }
    Ok(stream)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_multiaddr_to_websocket_url_ws() {
        let addr: Multiaddr = "/ip4/127.0.0.1/tcp/80/ws".parse().unwrap();
        let url = multiaddr_to_websocket_url(&addr).unwrap();
        assert_eq!(url, "ws://127.0.0.1:80");
    }

    #[test]
    fn test_multiaddr_to_websocket_url_wss() {
        let addr: Multiaddr = "/ip4/127.0.0.1/tcp/443/ws".parse().unwrap();
        let url = multiaddr_to_websocket_url(&addr).unwrap();
        assert_eq!(url, "wss://127.0.0.1:443");
    }

    #[test]
    fn test_multiaddr_to_websocket_url_wss_protocol() {
        let addr: Multiaddr = "/dns4/example.com/tcp/9001/wss".parse().unwrap();
        let url = multiaddr_to_websocket_url(&addr).unwrap();
        assert_eq!(url, "wss://example.com:9001");
    }

    #[test]
    fn test_multiaddr_to_websocket_url_invalid() {
        let addr: Multiaddr = "/ip4/127.0.0.1/tcp/80".parse().unwrap();
        let result = multiaddr_to_websocket_url(&addr);
        assert!(result.is_err());
    }

    #[test]
    fn test_websocket_transport_creation() {
        let transport =
            WebSocketTransport::new("ws://localhost:8080".to_string(), Duration::from_secs(10));
        assert!(!transport.is_connected());
        assert_eq!(transport.url, "ws://localhost:8080");
    }

    #[tokio::test]
    async fn test_websocket_transport_diagnostics() {
        let addr: Multiaddr = "/ip4/127.0.0.1/tcp/80/ws".parse().unwrap();
        let error = WebSocketTransportError::ConnectionFailed("test error".to_string());
        let diagnosed = diagnose_websocket_error(error, &addr);

        match diagnosed {
            InternetTransportError::ConnectionFailed(msg) => {
                assert!(msg.contains("WebSocket connection failed"));
            }
            _ => panic!("Wrong error type"),
        }
    }

    #[test]
    fn proxy_spec_parses_scheme_host_port_and_defaults() {
        assert_eq!(
            parse_proxy_spec("http://proxy.corp:3128").unwrap(),
            ProxySpec {
                host: "proxy.corp".to_string(),
                port: 3128,
                auth: None
            }
        );
        // A bare host:port is what most shells export.
        assert_eq!(
            parse_proxy_spec("10.0.0.5:8080").unwrap(),
            ProxySpec {
                host: "10.0.0.5".to_string(),
                port: 8080,
                auth: None
            }
        );
        // No port at all means 80, and a trailing slash is not part of the host.
        assert_eq!(parse_proxy_spec("http://proxy.corp/").unwrap().port, 80);
    }

    #[test]
    fn proxy_spec_parses_ipv6_and_credentials() {
        let spec = parse_proxy_spec("http://user:p%40ss@[2001:db8::1]:3128").unwrap();
        assert_eq!(spec.host, "2001:db8::1");
        assert_eq!(spec.port, 3128);
        assert_eq!(spec.auth.as_deref(), Some("user:p%40ss"));
        assert_eq!(spec.authority(), "[2001:db8::1]:3128");
        // The header is the base64 of the credentials exactly as configured.
        assert_eq!(
            spec.authorization_header().as_deref(),
            Some("Proxy-Authorization: Basic dXNlcjpwJTQwc3M=\r\n")
        );
        assert!(parse_proxy_spec("http://2001:db8::1:3128").is_err());
    }

    #[test]
    fn unsupported_or_malformed_proxies_are_reported_not_silently_direct() {
        for raw in [
            "socks5://127.0.0.1:9050",
            "https://proxy.corp:3128",
            "http://user@proxy.corp:3128",
            "http://:3128",
            "http://proxy.corp:notaport",
            // A newline here would end the CONNECT request line early and let
            // the remainder become headers of the attacker's choosing.
            "http://proxy.corp:3128\r\nX-Injected: 1",
            "http://user:pa\r\nss@proxy.corp:3128",
            "   ",
        ] {
            assert!(parse_proxy_spec(raw).is_err(), "accepted {raw}");
        }
    }

    #[test]
    fn proxy_lookup_prefers_https_then_http_and_skips_unusable() {
        let lookup = |name: &str| match name {
            "HTTPS_PROXY" => Some("http://tls-proxy:3128".to_string()),
            "HTTP_PROXY" => Some("http://plain-proxy:3128".to_string()),
            _ => None,
        };
        let spec = proxy_from_lookup(lookup).unwrap();
        assert_eq!(spec.host, "tls-proxy");

        // An unsupported value is skipped rather than disabling the proxy
        // chain: the next variable still applies.
        let mixed = |name: &str| match name {
            "HTTPS_PROXY" => Some("socks5://127.0.0.1:9050".to_string()),
            "HTTP_PROXY" => Some("http://plain-proxy:3128".to_string()),
            _ => None,
        };
        assert_eq!(proxy_from_lookup(mixed).unwrap().host, "plain-proxy");

        // An empty value means "not configured", not "proxy at :80".
        let empty = |name: &str| match name {
            "HTTPS_PROXY" => Some(String::new()),
            "ALL_PROXY" => Some("http://all-proxy:3128".to_string()),
            _ => None,
        };
        assert_eq!(proxy_from_lookup(empty).unwrap().host, "all-proxy");
        assert!(proxy_from_lookup(|_| None).is_none());
    }

    #[test]
    fn ws_urls_yield_the_target_the_tunnel_must_reach() {
        assert_eq!(
            parse_ws_url("ws://relay.example:9001").unwrap(),
            WsTarget {
                host: "relay.example".to_string(),
                port: 9001,
                tls: false
            }
        );
        assert_eq!(parse_ws_url("wss://relay.example/").unwrap().port, 443);
        assert_eq!(parse_ws_url("ws://relay.example").unwrap().port, 80);
        assert!(parse_ws_url("wss://relay.example/path?q=1").unwrap().tls);
        let v6 = parse_ws_url("wss://[2001:db8::2]:9001/x").unwrap();
        assert_eq!(v6.host, "2001:db8::2");
        assert_eq!(v6.authority(), "[2001:db8::2]:9001");
        assert!(parse_ws_url("http://relay.example").is_none());
        assert!(parse_ws_url("wss://").is_none());
    }

    #[test]
    fn connect_request_names_the_target_and_carries_only_the_configured_auth() {
        let bare = build_connect_request("relay.example:9001", None);
        assert!(bare.starts_with("CONNECT relay.example:9001 HTTP/1.1\r\n"));
        assert!(bare.contains("Host: relay.example:9001\r\n"));
        assert!(!bare.contains("Proxy-Authorization"));
        assert!(bare.ends_with("\r\n\r\n"));

        let with_auth = build_connect_request(
            "relay.example:443",
            Some("Proxy-Authorization: Basic dXNlcjpwYXNz\r\n"),
        );
        assert!(with_auth.contains("Proxy-Authorization: Basic dXNlcjpwYXNz\r\n"));
    }

    #[test]
    fn connect_status_reads_only_a_real_http_status_line() {
        assert_eq!(
            parse_connect_status(b"HTTP/1.1 200 Connection established\r\n\r\n"),
            Some(200)
        );
        assert_eq!(parse_connect_status(b"HTTP/1.0 407 Proxy Authentication Required\r\n"), Some(407));
        assert_eq!(parse_connect_status(b"  HTTP/1.1 204 No Content\r\n"), Some(204));
        assert_eq!(parse_connect_status(b"<html>blocked</html>"), None);
        assert_eq!(parse_connect_status(b"HTTP/1.1\r\n"), None);
    }
}
