//! TCP socket tuning (`TCP_NODELAY` and conservative Linux `TCP_KEEPALIVE`) for the daemon
//! HTTP/WebSocket listener.

use std::os::fd::AsRawFd;
use tokio::net::{TcpListener, TcpStream};

/// Conservative VM zombie-socket safety net (battery-friendly for idle mobile clients).
#[cfg(target_os = "linux")]
const TCP_KEEPALIVE_IDLE_SECS: libc::c_int = 90;
#[cfg(target_os = "linux")]
const TCP_KEEPALIVE_INTERVAL_SECS: libc::c_int = 15;
#[cfg(target_os = "linux")]
const TCP_KEEPALIVE_RETRIES: libc::c_int = 3;

pub(super) fn configure_tcp_stream(stream: &TcpStream) {
    let _ = stream.set_nodelay(true);
    set_tcp_keepalive(stream);
}

#[cfg(target_os = "linux")]
fn set_tcp_keepalive(stream: &TcpStream) {
    let fd = stream.as_raw_fd();
    let enable: libc::c_int = 1;
    let idle = TCP_KEEPALIVE_IDLE_SECS;
    let interval = TCP_KEEPALIVE_INTERVAL_SECS;
    let retries = TCP_KEEPALIVE_RETRIES;
    let optlen = std::mem::size_of::<libc::c_int>() as libc::socklen_t;
    // SAFETY: `fd` is a live TCP socket owned by `stream`, and each pointer references a valid
    // `c_int` value for the duration of the syscall.
    unsafe {
        let _ = libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_KEEPALIVE,
            (&raw const enable).cast(),
            optlen,
        );
        let _ = libc::setsockopt(
            fd,
            libc::IPPROTO_TCP,
            libc::TCP_KEEPIDLE,
            (&raw const idle).cast(),
            optlen,
        );
        let _ = libc::setsockopt(
            fd,
            libc::IPPROTO_TCP,
            libc::TCP_KEEPINTVL,
            (&raw const interval).cast(),
            optlen,
        );
        let _ = libc::setsockopt(
            fd,
            libc::IPPROTO_TCP,
            libc::TCP_KEEPCNT,
            (&raw const retries).cast(),
            optlen,
        );
    }
}

#[cfg(not(target_os = "linux"))]
fn set_tcp_keepalive(_stream: &TcpStream) {}

pub(super) fn tune_listener(
    listener: TcpListener,
) -> impl axum::serve::Listener<Io = TcpStream, Addr = std::net::SocketAddr> {
    use axum::serve::ListenerExt;
    listener.tap_io(|stream| {
        configure_tcp_stream(stream);
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(target_os = "linux")]
    fn getsockopt_int(fd: std::os::fd::RawFd, level: libc::c_int, opt: libc::c_int) -> libc::c_int {
        let mut val: libc::c_int = 0;
        let mut len = std::mem::size_of::<libc::c_int>() as libc::socklen_t;
        // SAFETY: `fd` is a live TCP socket and `val`/`len` are valid stack pointers for the call.
        let rc = unsafe { libc::getsockopt(fd, level, opt, (&raw mut val).cast(), &mut len) };
        assert_eq!(
            rc,
            0,
            "getsockopt failed: {}",
            std::io::Error::last_os_error()
        );
        val
    }

    #[tokio::test]
    async fn configure_tcp_stream_sets_nodelay_and_conservative_keepalive() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let client_fut = TcpStream::connect(addr);
        let (accept_res, connect_res) = tokio::join!(listener.accept(), client_fut);
        let (server_stream, _) = accept_res.unwrap();
        let _client_stream = connect_res.unwrap();

        configure_tcp_stream(&server_stream);
        assert!(server_stream.nodelay().unwrap());

        #[cfg(target_os = "linux")]
        {
            let fd = server_stream.as_raw_fd();
            assert_eq!(getsockopt_int(fd, libc::IPPROTO_TCP, libc::TCP_NODELAY), 1);
            assert_eq!(getsockopt_int(fd, libc::SOL_SOCKET, libc::SO_KEEPALIVE), 1);
            assert_eq!(
                getsockopt_int(fd, libc::IPPROTO_TCP, libc::TCP_KEEPIDLE),
                90
            );
            assert_eq!(
                getsockopt_int(fd, libc::IPPROTO_TCP, libc::TCP_KEEPINTVL),
                15
            );
            assert_eq!(getsockopt_int(fd, libc::IPPROTO_TCP, libc::TCP_KEEPCNT), 3);
        }
    }
}
