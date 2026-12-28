package nakis

import (
	"context"
	"crypto/tls"
	"errors"
	"net"
	"net/netip"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"

	"libcore/nakis/internal/config"
	"libcore/nakis/internal/protocol"
	"libcore/nakis/internal/runtime"

	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

const UpstreamCommit = "10441a8f1af5eec4869c17ca51bea93825c23e70"

func (o OutboundOptions) modern() bool {
	return o.Key != nil || o.Security != "" || o.DoH != nil || o.MaxCarriers != nil || o.MaxStreams != nil || o.Window != nil || o.MaxWindow != nil
}

func modernConfig(o OutboundOptions) (config.Client, error) {
	c := config.CozyClient()
	if o.Key == nil {
		return c, errors.New("nakis: key is required for NMUX")
	}
	if o.UUID != "" || o.TLS != nil || o.DialTimeout != 0 || o.HandshakeTimeout != 0 || o.Keepalive != 0 ||
		o.Congestion != "" || o.PoolLo != nil || o.PoolHi != nil || o.PoolMaxAge != nil || o.PoolMaxUses != nil ||
		o.RaceCount != nil || o.SendQuiet != nil || o.ShapeWait != 0 || o.HalfCloseTimeout != 0 || o.UDPJitter != nil {
		return c, errors.New("nakis: cannot combine key with legacy UUID protocol options")
	}
	host := strings.TrimSpace(o.Server)
	if o.ServerPort == 0 {
		// Raw outbound overrides can contain the standalone comma-separated
		// host:port list. Tidy still rejects a missing port or empty entry.
		c.Server = host
	} else {
		if strings.HasPrefix(host, "[") && strings.HasSuffix(host, "]") {
			host = host[1 : len(host)-1]
		}
		c.Server = net.JoinHostPort(host, strconv.Itoa(int(o.ServerPort)))
	}
	if len(o.ServerAlternates) > 0 {
		c.Server += "," + strings.Join(o.ServerAlternates, ",")
	}
	c.Key = *o.Key
	c.Security = o.Security
	c.SNI = o.SNI
	c.TLSPins = slices.Clone(o.TLSPins)
	c.ECHConfig = o.ECHConfig
	c.DoH = slices.Clone(o.DoH)
	c.ShapeUp = slices.Clone(o.ShapeUp)
	// Keep explicit zeros, especially send_tail. Defaults only apply to absent fields.
	if o.MaxCarriers != nil {
		c.MaxCarriers = *o.MaxCarriers
	}
	if o.MaxStreams != nil {
		c.MaxStreams = *o.MaxStreams
	}
	if o.Window != nil {
		c.Window = *o.Window
	}
	if o.MaxWindow != nil {
		c.MaxWindow = *o.MaxWindow
	}
	if o.SendPack != nil {
		c.SendPack = *o.SendPack
	}
	if o.SendTail != nil {
		c.SendTail = *o.SendTail
	}
	err := c.Tidy()
	return c, err
}

func needsResolver(c config.Client) bool {
	for _, server := range strings.Split(c.Server, ",") {
		h, _, _ := net.SplitHostPort(server)
		if _, err := netip.ParseAddr(h); err != nil {
			return true
		}
	}
	for _, raw := range c.DoH {
		u, _ := url.Parse(raw) // validated by Tidy
		if _, err := netip.ParseAddr(u.Hostname()); err != nil {
			return true
		}
	}
	return false
}

type muxPool struct{ *runtime.Kitten }

func newMuxPool(ctx context.Context, cfg config.Client, d N.Dialer, trust *tls.Config) (*muxPool, error) {
	dial := func(call context.Context, network, address string) (net.Conn, error) {
		return d.DialContext(call, network, M.ParseSocksaddr(address))
	}
	client, err := runtime.Hatch(ctx, cfg, dial, trust)
	if err != nil {
		return nil, err
	}
	return &muxPool{client}, nil
}

func (p *muxPool) close() { p.Close() }
func (p *muxPool) dial(ctx context.Context, dst M.Socksaddr) (net.Conn, error) {
	addr, err := protocol.PackAddr(dst.AddrString(), dst.Port)
	if err != nil {
		return nil, err
	}
	return p.Dial(ctx, addr)
}

func (p *muxPool) listenPacket(ctx context.Context) (net.PacketConn, error) {
	st, err := p.ListenPacket(ctx)
	if err != nil {
		return nil, err
	}
	return &puffConn{st}, nil
}

// A Puff is only a datagram association. Do not expose Wisp.Read/Write to
// generic connection wrappers, which would treat it as a Flow.
type puffConn struct{ stream *runtime.Puff }

func (p *puffConn) LocalAddr() net.Addr                { return p.stream.LocalAddr() }
func (p *puffConn) Close() error                       { return p.stream.Close() }
func (p *puffConn) SetDeadline(t time.Time) error      { return p.stream.SetDeadline(t) }
func (p *puffConn) SetReadDeadline(t time.Time) error  { return p.stream.SetReadDeadline(t) }
func (p *puffConn) SetWriteDeadline(t time.Time) error { return p.stream.SetWriteDeadline(t) }

func (p *puffConn) ReadFrom(b []byte) (int, net.Addr, error) {
	data, err := p.stream.ReadPuff()
	if err != nil {
		return 0, nil, err
	}
	host, port, payload, err := protocol.UnpackPuff(data)
	if err != nil {
		return 0, nil, err
	}
	addr := M.ParseSocksaddrHostPort(host, port)
	if addr.IsIP() {
		return copy(b, payload), addr.UDPAddr(), nil
	}
	return copy(b, payload), addr, nil
}

func (p *puffConn) WriteTo(b []byte, addr net.Addr) (int, error) {
	dst := M.SocksaddrFromNet(addr)
	data, err := protocol.PackPuff(dst.AddrString(), dst.Port, b)
	if err != nil {
		return 0, err
	}
	if err = p.stream.WritePuff(data); err != nil {
		return 0, err
	}
	return len(b), nil
}
