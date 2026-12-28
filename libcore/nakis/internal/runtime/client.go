package runtime

import (
	"context"
	"crypto/hmac"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"math/rand"
	"net"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"libcore/nakis/internal/autotune"
	"libcore/nakis/internal/config"
	"libcore/nakis/internal/doh"
	"libcore/nakis/internal/nmux"
	"libcore/nakis/internal/paw"
	"libcore/nakis/internal/protocol"
	"libcore/nakis/internal/resolver"
	"libcore/nakis/internal/secure"
)

const (
	spawnCap = 16
	raceStep = 50 * time.Millisecond
	scoreCap = 4096
)

var errSkipped = errors.New("dial skipped")

type tuning struct {
	poolHi int
	raceN  int
}

type carrier struct {
	sess     *nmux.Den
	seq      uint64
	reserved atomic.Int32
	opened   time.Time
}

func (c *carrier) alive() bool { return c.sess != nil && c.sess.Err() == nil }

type furPool struct {
	maxCarriers int
	maxStreams  int
	mu          sync.Mutex
	all         []*carrier
	closed      bool
	onAdd       func(*carrier)
	seq         atomic.Uint64
	changed     chan struct{}
}

func newFurPool(maxCarriers, maxStreams int) *furPool {
	return &furPool{maxCarriers: maxCarriers, maxStreams: maxStreams, changed: make(chan struct{})}
}

func (p *furPool) notifyLocked() {
	if p.changed == nil {
		p.changed = make(chan struct{})
		return
	}
	close(p.changed)
	p.changed = make(chan struct{})
}

func (p *furPool) notify() {
	p.mu.Lock()
	p.notifyLocked()
	p.mu.Unlock()
}

func (p *furPool) waitCh() <-chan struct{} {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.changed
}

func (p *furPool) add(c *carrier) bool {
	if c == nil {
		return false
	}
	c.seq = p.seq.Add(1)
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		_ = c.sess.Close()
		return false
	}
	changed := false
	dead := p.all[:0]
	for _, old := range p.all {
		if old.alive() {
			dead = append(dead, old)
		} else {
			changed = true
			_ = old.sess.Close()
		}
	}
	p.all = dead
	if len(p.all) >= p.maxCarriers {
		for i, old := range p.all {
			if old.sess.NumStreams() == 0 && old.reserved.Load() == 0 {
				p.all = append(p.all[:i], p.all[i+1:]...)
				changed = true
				_ = old.sess.Close()
				break
			}
		}
	}
	if len(p.all) >= p.maxCarriers {
		if changed {
			p.notifyLocked()
		}
		p.mu.Unlock()
		_ = c.sess.Close()
		return false
	}
	p.all = append(p.all, c)
	onAdd := p.onAdd
	p.notifyLocked()
	p.mu.Unlock()
	if onAdd != nil {
		go onAdd(c)
	}
	return true
}

func (p *furPool) pick() *carrier {
	p.mu.Lock()
	defer p.mu.Unlock()
	var best *carrier
	var bestWait time.Duration
	var fallback *carrier
	var fallbackWait time.Duration
	var bestRTT time.Duration
	for _, c := range p.all {
		if !c.alive() || c.sess.Draining() {
			continue
		}
		if c.sess.NumStreams()+int(c.reserved.Load()) >= p.maxStreams {
			continue
		}
		r := c.sess.RTT()
		if r > 0 && (bestRTT == 0 || r < bestRTT) {
			bestRTT = r
		}
	}
	for _, c := range p.all {
		if !c.alive() || c.sess.Draining() {
			continue
		}
		n := c.sess.NumStreams() + int(c.reserved.Load())
		if n >= p.maxStreams {
			continue
		}
		rtt := c.sess.RTT()
		if rtt <= 0 {
			rtt = 100 * time.Millisecond
		}
		wait := rtt + time.Duration(n)*rtt/4
		if fallback == nil || wait < fallbackWait {
			fallback, fallbackWait = c, wait
		}
		if bestRTT > 0 && rtt > bestRTT*3/2+50*time.Millisecond {
			continue
		}
		if best == nil || wait < bestWait || (wait == bestWait && c.seq > best.seq) {
			best, bestWait = c, wait
		}
	}
	if best == nil {
		best = fallback
	}
	if best != nil {
		best.reserved.Add(1)
	}
	return best
}
func (p *furPool) drop(c *carrier) {
	p.mu.Lock()
	for i, x := range p.all {
		if x == c {
			p.all = append(p.all[:i], p.all[i+1:]...)
			break
		}
	}
	p.notifyLocked()
	p.mu.Unlock()
	_ = c.sess.Close()
}

func (p *furPool) counts() (total, idle int) {
	p.mu.Lock()
	defer p.mu.Unlock()
	live := p.all[:0]
	removed := false
	for _, c := range p.all {
		if !c.alive() {
			removed = true
			_ = c.sess.Close()
			continue
		}
		live = append(live, c)
		if c.sess.NumStreams() == 0 && c.reserved.Load() == 0 {
			idle++
		}
	}
	p.all = live
	if removed {
		p.notifyLocked()
	}
	return len(live), idle
}

func (p *furPool) sweep(maxAge time.Duration, keepIdle int) {
	p.mu.Lock()
	var dead, old []*carrier
	now := time.Now()
	live := p.all[:0]
	for _, c := range p.all {
		if !c.alive() {
			dead = append(dead, c)
			continue
		}
		live = append(live, c)
		if c.sess.NumStreams() == 0 && c.reserved.Load() == 0 && now.Sub(c.opened) > maxAge {
			old = append(old, c)
		}
	}
	p.all = live
	if keepIdle > len(old) {
		keepIdle = len(old)
	}
	if keepIdle < 0 {
		keepIdle = 0
	}
	if len(old) > keepIdle {
		sort.Slice(old, func(i, j int) bool { return old[i].opened.After(old[j].opened) })
		drop := old[keepIdle:]
		keep := make(map[*carrier]bool, len(drop))
		for _, c := range drop {
			keep[c] = true
		}
		out := p.all[:0]
		for _, c := range p.all {
			if !keep[c] {
				out = append(out, c)
			}
		}
		p.all = out
		old = drop
	} else {
		old = nil
	}
	if len(dead)+len(old) > 0 {
		p.notifyLocked()
	}
	p.mu.Unlock()
	for _, c := range append(dead, old...) {
		_ = c.sess.Close()
	}
}

func (p *furPool) closeAll() {
	p.mu.Lock()
	p.closed = true
	all := p.all
	p.all = nil
	p.notifyLocked()
	p.mu.Unlock()
	for _, c := range all {
		_ = c.sess.Close()
	}
}

type Kitten struct {
	cfg     config.Client
	scout   *scout
	muxOpts nmux.Tune
	tuner   *autotune.Tuner
	pool    *furPool
	cloud   *doh.Cloud

	ctx       context.Context
	cancel    context.CancelFunc
	startOnce sync.Once
	loop      sync.WaitGroup
	kick      chan struct{}
	work      sync.WaitGroup

	mu        sync.Mutex
	want      int
	used      int
	miss      int
	calm      int
	fails     int
	tuneFails int
	flying    int
	hold      time.Time
	hits      uint64
	misses    uint64
	tuneNow   atomic.Pointer[tuning]
	tuneFast  tuning
	tuneMid   tuning
	tuneSlow  tuning
	tuneLap   int
}

func Hatch(parent context.Context, cfg config.Client, dial DialFunc, trust *tls.Config) (*Kitten, error) {
	key, err := paw.Pick(cfg.Key)
	if err != nil {
		return nil, err
	}
	enc := cfg.Security == "enc"
	var tlsCfg *tls.Config
	if !enc {
		tlsCfg, err = secure.ClientTLS(secure.ClientKit{
			ServerName: cfg.SNI,
			Pins:       cfg.TLSPins,
			ECHConfig:  cfg.ECHConfig,
		})
		if err != nil {
			return nil, err
		}
	}
	if tlsCfg != nil {
		tlsCfg.RootCAs = trust.RootCAs
		tlsCfg.Time = trust.Time
	}
	ctx, cancel := context.WithCancel(parent)
	k := &Kitten{
		cfg:    cfg,
		ctx:    ctx,
		cancel: cancel,
		pool:   newFurPool(cfg.MaxCarriers, cfg.MaxStreams),
		tuner:  autotune.NewTuner(autotune.LimitsFor(cfg.SendPack, cfg.Window, cfg.MaxWindow, cfg.MaxStreams)),
		want:   poolLoDefault,
		kick:   make(chan struct{}, 1),
	}
	hi := max(cfg.MaxCarriers, 1)
	loHi := min(poolLoDefault+8, hi)
	k.tuneFast = tuning{poolHi: hi, raceN: 10}
	k.tuneMid = tuning{poolHi: hi, raceN: 3}
	k.tuneSlow = tuning{poolHi: max(loHi, min(poolLoDefault+8, hi)), raceN: 3}
	k.pool.onAdd = k.babysit
	k.muxOpts = clientMuxOptions(cfg, k.tuner)
	mid := k.tuneMid
	k.tuneNow.Store(&mid)
	k.scout = &scout{
		key:       key,
		tlsCfg:    tlsCfg,
		enc:       enc,
		handshake: handshakeTimeoutDefault,
		step:      raceStep,
		dial:      dial,
		spare: func(c *carrier) {
			if !k.pool.add(c) {
				_ = c.sess.Close()
			}
		},
		book: map[string]*scoreCard{},
		mux:  k.muxOpts,
	}
	if len(cfg.DoH) > 0 {
		// net/http may detach a TCP connect from the request context for connection reuse.
		// Keep even those in-flight DoH dials scoped to this network generation.
		k.cloud = doh.Open(cfg.DoH, func(call context.Context, network, address string) (net.Conn, error) {
			call, stop := context.WithCancel(call)
			defer stop()
			defer context.AfterFunc(ctx, stop)()
			return dial(call, network, address)
		}, trust)
		k.scout.dns = resolver.HatchNest(5*time.Second, dohLookup(k.cloud))
	}
	for _, item := range strings.Split(cfg.Server, ",") {
		host, port, err := net.SplitHostPort(strings.TrimSpace(item))
		if err != nil {
			cancel()
			return nil, err
		}
		k.scout.servers = append(k.scout.servers, hostPort{host, port})
	}
	return k, nil
}

func (k *Kitten) poke() {
	select {
	case k.kick <- struct{}{}:
	default:
	}
}

func (k *Kitten) start() {
	k.loop.Add(1)
	go func() {
		defer k.loop.Done()
		k.run()
	}()
	k.poke()
}

func (k *Kitten) run() {
	tk := time.NewTicker(time.Second)
	defer tk.Stop()
	for {
		select {
		case <-k.ctx.Done():
			return
		case <-k.kick:
		case <-tk.C:
			k.tick()
		}
		k.topUp()
	}
}

func (k *Kitten) tick() {
	k.mu.Lock()
	need := k.used + 1
	k.used = 0

	switch {
	case k.miss > 0:
		k.want += max(k.miss*4, 4)
		k.calm = 0
	case need > k.want:
		k.want = need + need/2
		k.calm = 0
	default:
		k.calm++
		if k.calm >= 10 && k.want > poolLoDefault && k.want > need*2 {
			k.want = max(k.want-k.want/8, poolLoDefault)
			k.calm = 0
		}
	}
	k.want = min(max(k.want, poolLoDefault), min(k.tuneNow.Load().poolHi, k.cfg.MaxCarriers))
	k.miss = 0
	k.mu.Unlock()
	k.pool.sweep(poolMaxAgeDefault, poolWarmIdle)
	k.retune()
}

func (k *Kitten) topUp() {
	total, idle := k.pool.counts()
	k.mu.Lock()
	if time.Now().Before(k.hold) {
		k.mu.Unlock()
		return
	}
	target := min(k.want, k.cfg.MaxCarriers)
	n := target - total
	if n == 0 && idle == 0 && total < k.cfg.MaxCarriers {
		n = 1
	}
	if n > spawnCap-k.flying {
		n = spawnCap - k.flying
	}
	if n <= 0 {
		k.mu.Unlock()
		return
	}
	k.flying += n
	k.mu.Unlock()
	for i := 0; i < n; i++ {
		k.work.Add(1)
		go k.spawn()
	}
}

func (k *Kitten) spawn() {
	defer k.work.Done()
	c, err := k.scout.dialOne(k.ctx)
	k.mu.Lock()
	k.flying--
	if err != nil {
		k.fails++
		k.tuneFails++
		k.hold = time.Now().Add(500 * time.Millisecond << uint(min(k.fails, 6)))
	} else {
		k.fails = 0
	}
	k.mu.Unlock()
	if err != nil {
		return
	}
	if !k.pool.add(c) {
		_ = c.sess.Close()
		return
	}

}

func (k *Kitten) lease(ctx context.Context) (*carrier, error) {
	for {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		if err := k.ctx.Err(); err != nil {
			return nil, err
		}
		ch := k.pool.waitCh()
		if c := k.pool.pick(); c != nil {
			k.mu.Lock()
			k.hits++
			k.mu.Unlock()
			return c, nil
		}
		total, _ := k.pool.counts()
		if total >= k.cfg.MaxCarriers {
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-k.ctx.Done():
				return nil, k.ctx.Err()
			case <-ch:
			}
			continue
		}
		k.mu.Lock()
		k.miss++
		k.misses++
		k.mu.Unlock()
		c, err := k.scout.race(ctx, k.tuneNow.Load().raceN)
		if err != nil {
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			return nil, err
		}
		c.reserved.Add(1)
		if !k.pool.add(c) {
			c.reserved.Add(-1)
			_ = c.sess.Close()
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-k.ctx.Done():
				return nil, k.ctx.Err()
			case <-ch:
			}
			continue
		}
		return c, nil
	}
}

func (k *Kitten) openWisp(ctx context.Context, kind byte, addr []byte) (*nmux.Wisp, *carrier, error) {
	var finalErr error
	for i := 0; i < 2; i++ {
		c, err := k.lease(ctx)
		if err != nil {
			return nil, nil, err
		}
		st, err := c.sess.Open(kind, addr)
		c.reserved.Add(-1)
		if err == nil {
			k.poke()
			return st, c, nil
		}
		finalErr = err
		k.pool.drop(c)
	}
	return nil, nil, finalErr
}

type hostPort struct{ host, port string }

type scoreCard struct {
	lat       int64
	fails     int
	coolUntil time.Time
}

type scout struct {
	servers   []hostPort
	dial      DialFunc
	key       paw.Key
	tlsCfg    *tls.Config
	enc       bool
	handshake time.Duration
	step      time.Duration
	dns       *resolver.Nest
	spare     func(*carrier)

	bookMu sync.Mutex
	book   map[string]*scoreCard
	mux    nmux.Tune
	rtt    int64
}

func (s *scout) avgRTT() int64 {
	s.bookMu.Lock()
	defer s.bookMu.Unlock()
	return s.rtt
}

func (s *scout) grade(addr string, d time.Duration, ok bool) {
	s.bookMu.Lock()
	defer s.bookMu.Unlock()
	card := s.book[addr]
	if card == nil {
		if len(s.book) >= scoreCap {
			for k := range s.book {
				delete(s.book, k)
				break
			}
		}
		card = &scoreCard{}
		s.book[addr] = card
	}
	if !ok {
		card.fails = min(card.fails+1, 10)
		card.coolUntil = time.Now().Add(min(time.Duration(card.fails)*2*time.Second, time.Minute))
		card.lat = min(card.lat*2+int64(time.Second), int64(30*time.Second))
		return
	}
	card.fails = 0
	card.coolUntil = time.Time{}
	if card.lat == 0 || card.lat >= int64(time.Second) {
		card.lat = int64(d)
	} else {
		card.lat += (int64(d) - card.lat) / 4
	}
	if d > 0 {
		if s.rtt == 0 {
			s.rtt = int64(d)
		} else {
			s.rtt += (int64(d) - s.rtt) / 8
		}
	}
}

func (s *scout) cost(addr string, now time.Time) int64 {
	card := s.book[addr]
	if card == nil {
		return int64(100 * time.Millisecond)
	}
	if now.Before(card.coolUntil) {
		return card.lat + int64(2*time.Second)
	}
	if card.lat > 0 {
		return card.lat
	}
	return int64(100 * time.Millisecond)
}

func (s *scout) candidates(ctx context.Context) ([]string, error) {
	var addrs []string
	var lastErr error
	for _, sv := range s.servers {
		// With no explicit DoH, pass hostnames through unchanged. The host
		// resolver or detour owns bootstrap and local-name policy.
		if s.dns == nil || !strings.Contains(sv.host, ".") || strings.HasSuffix(sv.host, ".local") {
			addrs = append(addrs, net.JoinHostPort(sv.host, sv.port))
			continue
		}
		ips, err := s.dns.Find(ctx, sv.host)
		if err != nil {
			lastErr = err
			continue
		}
		for _, ip := range resolver.Mix(ips) {
			addrs = append(addrs, net.JoinHostPort(ip, sv.port))
		}
	}
	if len(addrs) == 0 {
		if lastErr == nil {
			lastErr = errors.New("no address")
		}
		return nil, lastErr
	}
	rand.Shuffle(len(addrs), func(i, j int) { addrs[i], addrs[j] = addrs[j], addrs[i] })
	now := time.Now()
	costs := make(map[string]int64, len(addrs))
	s.bookMu.Lock()
	for _, a := range addrs {
		costs[a] = s.cost(a, now)
	}
	s.bookMu.Unlock()
	sort.SliceStable(addrs, func(i, j int) bool { return costs[addrs[i]] < costs[addrs[j]] })
	return addrs, nil
}

func (s *scout) secure(ctx context.Context, raw net.Conn) (*carrier, error) {
	tc := tls.Client(raw, s.tlsCfg)
	hctx, cancel := context.WithTimeout(ctx, s.handshake)
	err := tc.HandshakeContext(hctx)
	cancel()
	if err != nil {
		return nil, fmt.Errorf("tls: %w", err)
	}
	state := tc.ConnectionState()
	bind, err := state.ExportKeyingMaterial("nakis/bind", nil, 32)
	if err != nil {
		return nil, err
	}
	_ = tc.SetWriteDeadline(time.Now().Add(s.handshake))
	_, err = tc.Write(protocol.Purr(s.key, bind))
	_ = tc.SetWriteDeadline(time.Time{})
	if err != nil {
		return nil, err
	}
	_ = tc.SetReadDeadline(time.Now().Add(s.handshake))
	ack := make([]byte, protocol.AuthSize)
	if _, err := io.ReadFull(tc, ack); err != nil {
		_ = tc.Close()
		return nil, err
	}
	_ = tc.SetReadDeadline(time.Time{})
	if len(ack) != protocol.AuthSize || !hmac.Equal(protocol.Ack(s.key, bind), ack) {
		_ = tc.Close()
		return nil, errors.New("auth refused")
	}
	sess := nmux.ClientWith(tc, s.mux)
	return &carrier{sess: sess, opened: time.Now()}, nil
}
func (s *scout) dialTo(ctx context.Context, addr string) (*carrier, error) {
	start := time.Now()
	if s.enc {
		c, err := s.dialSeal(ctx, addr)
		if err != nil {
			if ctx.Err() == nil {
				s.grade(addr, 0, false)
			}
			return nil, err
		}
		s.grade(addr, time.Since(start), true)
		return c, nil
	}
	raw, err := s.dial(ctx, "tcp", addr)
	if err == nil {
		tuneConn(raw)
	}
	if err != nil {
		if ctx.Err() == nil {
			s.grade(addr, 0, false)
		}
		return nil, err
	}
	// A canceled generation must interrupt the TLS auth ACK read too.
	stop := context.AfterFunc(ctx, func() { _ = raw.Close() })
	c, err := s.secure(ctx, raw)
	if !stop() && err == nil {
		_ = c.sess.Close()
		return nil, ctx.Err()
	}
	if err != nil {
		_ = raw.Close()
		if ctx.Err() == nil {
			s.grade(addr, 0, false)
		}
		return nil, err
	}
	s.grade(addr, time.Since(start), true)
	return c, nil
}

func (s *scout) dialOne(ctx context.Context) (*carrier, error) {
	addrs, err := s.candidates(ctx)
	if err != nil {
		return nil, err
	}
	lastErr := errors.New("all dials failed")
	for _, a := range addrs {
		c, err := s.dialTo(ctx, a)
		if err == nil {
			return c, nil
		}
		lastErr = err
	}
	return nil, lastErr
}

type raceResult struct {
	c   *carrier
	err error
}

func (s *scout) race(ctx context.Context, width int) (*carrier, error) {
	addrs, err := s.candidates(ctx)
	if err != nil {
		return nil, err
	}
	if len(addrs) > width {
		addrs = addrs[:width]
	}
	raceCtx, cancel := context.WithCancel(ctx)
	results := make(chan raceResult, len(addrs))
	for i, addr := range addrs {
		go func(i int, addr string) {
			res := raceResult{err: errSkipped}
			defer func() {
				if r := recover(); r != nil {
					res = raceResult{err: fmt.Errorf("dial panic: %v", r)}
				}
				results <- res
			}()
			if i >= 2 {
				t := time.NewTimer(time.Duration(i-1) * s.step)
				defer t.Stop()
				select {
				case <-t.C:
				case <-raceCtx.Done():
					return
				}
			}
			c, err := s.dialTo(raceCtx, addr)
			res = raceResult{c: c, err: err}
		}(i, addr)
	}
	var lastErr error
	for i := range addrs {
		r := <-results
		if r.err == nil {
			cancel()
			go s.adoptLosers(results, len(addrs)-i-1, cancel)
			return r.c, nil
		}
		if !errors.Is(r.err, errSkipped) {
			lastErr = r.err
		}
	}
	cancel()
	if lastErr == nil {
		lastErr = errors.New("all dials skipped")
	}
	return nil, lastErr
}

func (s *scout) adoptLosers(results <-chan raceResult, left int, cancel context.CancelFunc) {
	for ; left > 0; left-- {
		r := <-results
		if r.err != nil || r.c == nil {
			continue
		}
		if s.spare != nil {
			s.spare(r.c)
		} else {
			_ = r.c.sess.Close()
		}
	}
	cancel()
}

func approach(cur, target int) int {
	step := (target - cur) / 3
	if step == 0 {
		switch {
		case target > cur:
			step = 1
		case target < cur:
			step = -1
		}
	}
	return cur + step
}

func (k *Kitten) pickTuning(fails, total int, hitRate float64, rtt int64) tuning {
	switch {
	case fails >= 3:
		return k.tuneFast
	case total < 8:
		return k.tuneMid
	case hitRate < 0.5:
		return k.tuneFast
	case fails == 0 && hitRate > 0.9 && rtt > 0 && rtt < int64(300*time.Millisecond):
		return k.tuneSlow
	default:
		return k.tuneMid
	}
}

func (k *Kitten) retune() {
	k.mu.Lock()
	k.tuneLap++
	if k.tuneLap < 3 {
		k.mu.Unlock()
		return
	}
	k.tuneLap = 0
	fails := k.tuneFails
	k.tuneFails = 0
	hits, misses := k.hits, k.misses
	k.hits, k.misses = 0, 0
	k.mu.Unlock()
	total := int(hits + misses)
	rate := -1.0
	if total >= 8 {
		rate = float64(hits) / float64(total)
	}
	cur := k.tuneNow.Load()
	goal := k.pickTuning(fails, total, rate, k.scout.avgRTT())
	next := tuning{poolHi: approach(cur.poolHi, goal.poolHi), raceN: approach(cur.raceN, goal.raceN)}
	next.poolHi = min(max(next.poolHi, min(poolLoDefault+4, k.cfg.MaxCarriers)), k.cfg.MaxCarriers)
	next.raceN = min(max(next.raceN, 2), 12)
	k.tuneNow.Store(&next)
}

func (k *Kitten) babysit(c *carrier) {
	tk := time.NewTicker(5 * time.Second)
	defer tk.Stop()
	ticks, next := 0, 1+rand.Intn(3)
	rest := 48*time.Second + time.Duration(rand.Intn(5))*5*time.Second
	for {
		select {
		case <-k.ctx.Done():
			return
		case <-c.sess.Done():
			k.pool.drop(c)
			return
		case <-tk.C:
			if !c.alive() {
				k.pool.drop(c)
				return
			}
			ticks++
			if ticks >= next {
				c.sess.PingNow()
				next = ticks + 2 + rand.Intn(3)
			}
			info := c.sess.Glance()
			if info.Streams == 0 && c.reserved.Load() == 0 && info.Idle > rest {
				k.pool.drop(c)
				return
			}
		}
	}
}
