package nakis

import (
	"context"
	"crypto/tls"
	"errors"
	"net"
	"sync"
	"time"

	"libcore/nakis/internal/config"
	"libcore/nakis/internal/runtime"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing/common/bufio"
	"github.com/sagernet/sing/common/json/badoption"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

var errClosed = errors.New("nakis: outbound closed")

func RegisterOutbound(registry *outbound.Registry) {
	outbound.Register[OutboundOptions](registry, Type, NewOutbound)
}

type clientPool interface {
	dial(context.Context, M.Socksaddr) (net.Conn, error)
	listenPacket(context.Context) (net.PacketConn, error)
	close()
}

type Outbound struct {
	outbound.Adapter
	legacy     clientConfig
	modern     *config.Client
	dialer     N.Dialer
	tlsContext context.Context

	mu     sync.Mutex
	ctx    context.Context
	pool   clientPool
	closed bool
}

var _ adapter.Lifecycle = (*Outbound)(nil)
var _ adapter.InterfaceUpdateListener = (*Outbound)(nil)

func NewOutbound(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, options OutboundOptions) (adapter.Outbound, error) {
	dialOptions := options.DialerOptions
	o := &Outbound{tlsContext: ctx}
	var remoteIsDomain bool
	var keepalive time.Duration
	var congestion string
	if options.modern() {
		cfg, err := modernConfig(options)
		if err != nil {
			return nil, err
		}
		o.modern = &cfg
		remoteIsDomain = needsResolver(cfg)
		keepalive = runtime.DefaultKeepalive
		if dialOptions.ConnectTimeout == 0 {
			dialOptions.ConnectTimeout = badoption.Duration(runtime.DefaultDialTimeout)
		}
	} else {
		cfg, err := resolveOptions(options)
		if err != nil {
			return nil, err
		}
		o.legacy = cfg
		for _, server := range cfg.servers {
			remoteIsDomain = remoteIsDomain || server.IsDomain()
		}
		keepalive = cfg.keepalive
		congestion = options.Congestion
	}
	if dialOptions.TCPKeepAlive == 0 {
		dialOptions.TCPKeepAlive = badoption.Duration(keepalive)
	}
	if dialOptions.TCPKeepAliveInterval == 0 {
		dialOptions.TCPKeepAliveInterval = badoption.Duration(keepalive)
	}
	d, err := dialer.New(ctx, dialOptions, remoteIsDomain)
	if err != nil {
		return nil, err
	}
	if congestion != "" && dialOptions.Detour == "" && setCongestion != nil {
		d = congestionDialer{Dialer: d, name: congestion, logger: logger}
	}
	o.dialer = d
	o.Adapter = outbound.NewAdapterWithDialerOptions(Type, tag, []string{N.NetworkTCP, N.NetworkUDP}, dialOptions)
	return o, nil
}

func (o *Outbound) createPool() (clientPool, error) {
	if o.modern != nil {
		return newMuxPool(o.ctx, *o.modern, o.dialer, &tls.Config{RootCAs: adapter.RootPoolFromContext(o.tlsContext)})
	}
	return newPool(o.ctx, o.legacy, o.dialer, clientTLS(o.tlsContext, o.legacy)), nil
}

func (o *Outbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateStart {
		return nil
	}
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.closed {
		return errClosed
	}
	if o.ctx == nil {
		o.ctx = scope.Context()
		pool, err := o.createPool()
		if err != nil {
			o.ctx = nil
			return err
		}
		o.pool = pool
		scope.Add(o.Close)
	}
	return nil
}

func (o *Outbound) Close() error {
	o.mu.Lock()
	o.closed = true
	old := o.pool
	o.pool = nil
	o.mu.Unlock()
	if old != nil {
		old.close()
	}
	return nil
}

func (o *Outbound) InterfaceUpdated(_ context.Context) {
	o.mu.Lock()
	old := o.pool
	o.pool = nil
	o.mu.Unlock()
	// Closing a carrier can wait for a detour. Do not hold the outbound
	// lock across those callbacks. Recreate lazily on the next dial.
	if old != nil {
		old.close()
	}
}

func (o *Outbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		pool, err := o.currentPool()
		if err != nil {
			return nil, err
		}
		return pool.dial(ctx, destination)
	case N.NetworkUDP:
		pc, err := o.ListenPacket(ctx, destination)
		if err != nil {
			return nil, err
		}
		return bufio.NewBindPacketConn(pc, destination), nil
	default:
		return nil, net.UnknownNetworkError(network)
	}
}

func (o *Outbound) ListenPacket(ctx context.Context, _ M.Socksaddr) (net.PacketConn, error) {
	pool, err := o.currentPool()
	if err != nil {
		return nil, err
	}
	return pool.listenPacket(ctx)
}

func (o *Outbound) currentPool() (clientPool, error) {
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.closed || o.ctx == nil || o.ctx.Err() != nil {
		return nil, errClosed
	}
	if o.pool == nil {
		pool, err := o.createPool()
		if err != nil {
			return nil, err
		}
		o.pool = pool
	}
	return o.pool, nil
}
