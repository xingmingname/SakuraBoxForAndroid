package runtime

import (
	"bytes"
	"context"
	"errors"
	"net"
	"time"

	"libcore/nakis/internal/nmux"
	"libcore/nakis/internal/protocol"
)

// All carrier and DoH connections must use the host's protected dialer.
type DialFunc func(context.Context, string, string) (net.Conn, error)

func (k *Kitten) Close() {
	k.cancel()
	k.startOnce.Do(func() {}) // Fence concurrent first use before waiting.
	k.pool.closeAll()
	k.loop.Wait()
	k.work.Wait()
	if k.cloud != nil {
		k.cloud.Close()
	}
}

// Start warm-up only when selected, not while registering every outbound in a group.
func (k *Kitten) acquire(ctx context.Context, kind byte, addr []byte) (*nmux.Wisp, *carrier, error) {
	if err := ctx.Err(); err != nil {
		return nil, nil, err
	}
	k.startOnce.Do(k.start)
	k.mu.Lock()
	k.used++
	k.mu.Unlock()
	acq, cancel := context.WithTimeout(ctx, acquireTimeoutDefault)
	defer cancel()
	return k.openWisp(acq, kind, addr)
}

// Limit acquisition and reply reads to this dial. Once returned, the stream
// belongs to the pool generation, not to the caller's transient dial context.
func (k *Kitten) Dial(ctx context.Context, dst []byte) (net.Conn, error) {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(k.ctx, cancel)()
	st, c, err := k.acquire(ctx, nmux.KindFlow, dst)
	if err != nil {
		return nil, err
	}
	conn := newReplayConn(k, ctx, dst, st, c)
	_ = conn.SetDeadline(time.Now().Add(acquireTimeoutDefault))
	stop := context.AfterFunc(ctx, func() { _ = conn.Abort() })
	err = conn.WaitReply()
	if !stop() || ctx.Err() != nil {
		err = ctx.Err()
	}
	if err != nil {
		_ = conn.Abort()
		k.pool.notify()
		return nil, err
	}
	_ = conn.SetDeadline(time.Time{})
	// WaitReply serializes the final retry. No concurrent user before return.
	conn.ctx = k.ctx
	return conn, nil
}

type Puff struct {
	*nmux.Wisp
	notify func()
}

func (p *Puff) Close() error {
	defer p.notify()
	return p.Wisp.Close()
}

func (k *Kitten) ListenPacket(ctx context.Context) (*Puff, error) {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(k.ctx, cancel)()
	st, _, err := k.acquire(ctx, nmux.KindPuff, nil)
	if err != nil {
		return nil, err
	}
	_ = st.SetReadDeadline(time.Now().Add(acquireTimeoutDefault))
	stop := context.AfterFunc(ctx, func() { _ = st.Abort() })
	ack, err := st.ReadPuff()
	if !stop() || ctx.Err() != nil {
		err = ctx.Err()
	}
	_ = st.SetReadDeadline(time.Time{})
	if err == nil && (len(ack) != 1 || ack[0] != protocol.Cozy) {
		err = errors.New("nakis: udp association refused")
		if len(ack) >= 3 && ack[0] == protocol.Oops && 3+int(ack[2]) <= len(ack) {
			err = protocol.ReadMew(bytes.NewReader(ack))
		}
	}
	if err != nil {
		_ = st.Abort()
		k.pool.notify()
		return nil, err
	}
	return &Puff{st, k.pool.notify}, nil
}
