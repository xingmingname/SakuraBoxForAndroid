//go:build linux

package runtime

import (
	"net"
	"syscall"
)

func tuneConn(c net.Conn) {
	tcp, ok := c.(*net.TCPConn)
	if !ok {
		return
	}
	raw, err := tcp.SyscallConn()
	if err != nil {
		return
	}
	_ = raw.Control(func(fd uintptr) {
		// Protect and interface selection are owned by sing-box. Apply the CLI's
		// best-effort TCP tuning only to a physical TCP connection.
		_ = syscall.SetsockoptString(int(fd), syscall.IPPROTO_TCP, syscall.TCP_CONGESTION, "bbr")
		_ = syscall.SetsockoptInt(int(fd), syscall.IPPROTO_TCP, 25, 16384)
	})
}
