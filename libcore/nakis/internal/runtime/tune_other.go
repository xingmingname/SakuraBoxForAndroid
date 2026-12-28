//go:build !linux

package runtime

import (
	"net"
)

func tuneConn(c net.Conn) {}
