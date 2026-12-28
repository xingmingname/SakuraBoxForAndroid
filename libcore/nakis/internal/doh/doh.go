package doh

import (
	"context"
	"crypto/tls"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/net/dns/dnsmessage"

	"libcore/nakis/internal/race"
)

const (
	queryStagger = 400 * time.Millisecond
	queryTimeout = 5 * time.Second
	minTTL       = time.Minute
	maxTTL       = time.Hour
	failTTL      = 5 * time.Second
	maxCache     = 4096
	padBlock     = 128
)

var errNoHome = errors.New("doh: no address")

type Cloud struct {
	servers []string

	hc    *http.Client
	best  atomic.Int32
	mu    sync.Mutex
	cache map[string]*crumb
}

type crumb struct {
	done    chan struct{}
	ips     []netip.Addr
	err     error
	expires time.Time
}

func (r *Cloud) Close() { r.hc.CloseIdleConnections() }

func Open(servers []string, dial func(context.Context, string, string) (net.Conn, error), config *tls.Config) *Cloud {
	t := &http.Transport{DialContext: dial, TLSClientConfig: config, ForceAttemptHTTP2: true, MaxIdleConnsPerHost: 1, IdleConnTimeout: 2 * time.Minute, TLSHandshakeTimeout: queryTimeout}
	return &Cloud{servers: servers, hc: &http.Client{Transport: t, Timeout: queryTimeout}, cache: make(map[string]*crumb)}
}

func (r *Cloud) Lookup(ctx context.Context, host string) ([]netip.Addr, error) {
	if ip, err := netip.ParseAddr(host); err == nil {
		return []netip.Addr{ip.Unmap()}, nil
	}
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	r.mu.Lock()
	e := r.cache[host]
	if e == nil || shut(e.done) && time.Now().After(e.expires) {
		e = &crumb{done: make(chan struct{})}
		r.stash(host, e)
		r.mu.Unlock()
		e.ips, e.err, e.expires = r.peek(ctx, host)
		if ctx.Err() != nil && e.err != nil {
			e.expires = time.Time{}
		}
		close(e.done)
	} else {
		r.mu.Unlock()
	}
	select {
	case <-e.done:
		return e.ips, e.err
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

func shut(c chan struct{}) bool {
	select {
	case <-c:
		return true
	default:
		return false
	}
}

func (r *Cloud) stash(host string, e *crumb) {
	if len(r.cache) >= maxCache {
		now := time.Now()
		for h, v := range r.cache {
			if shut(v.done) && now.After(v.expires) {
				delete(r.cache, h)
			}
		}
		for h := range r.cache {
			if len(r.cache) < maxCache/2 {
				break
			}
			delete(r.cache, h)
		}
	}
	r.cache[host] = e
}

func (r *Cloud) peek(parent context.Context, host string) ([]netip.Addr, error, time.Time) {
	ctx, cancel := context.WithTimeout(parent, 2*queryTimeout)
	defer cancel()
	type answer struct {
		ips []netip.Addr
		ttl time.Duration
	}
	best := int(r.best.Load())
	a, err := race.First(ctx, len(r.servers), queryStagger, func(ctx context.Context, i int) (answer, error) {
		s := (best + i) % len(r.servers)
		ips, ttl, err := r.ask(ctx, s, host)
		if err != nil {
			return answer{}, err
		}
		if len(ips) == 0 {
			return answer{}, errNoHome
		}
		r.best.Store(int32(s))
		return answer{ips, ttl}, nil
	}, nil)
	if err != nil {
		return nil, err, time.Now().Add(failTTL)
	}
	return a.ips, nil, time.Now().Add(min(max(a.ttl, minTTL), maxTTL))
}

func (r *Cloud) ask(ctx context.Context, s int, host string) ([]netip.Addr, time.Duration, error) {
	type one struct {
		ips []netip.Addr
		ttl time.Duration
		rc  string
		err error
	}
	ch := make(chan one, 2)
	for _, qt := range []dnsmessage.Type{dnsmessage.TypeA, dnsmessage.TypeAAAA} {
		go func(qt dnsmessage.Type) {
			defer func() {
				if r := recover(); r != nil {
					ch <- one{err: fmt.Errorf("doh panic: %v", r)}
				}
			}()
			ips, ttl, rc, err := r.askType(ctx, s, host, qt)
			ch <- one{ips, ttl, rc, err}
		}(qt)
	}
	var out []netip.Addr
	seen := map[netip.Addr]bool{}
	var ttl time.Duration
	var lastErr error
	notFound := 0
	ok := 0
	for i := 0; i < 2; i++ {
		o := <-ch
		if o.err != nil {
			lastErr = o.err
			continue
		}
		if o.rc == "NXDOMAIN" {
			notFound++
			continue
		}
		ok++
		for _, ip := range o.ips {
			if !seen[ip] {
				seen[ip] = true
				out = append(out, ip)
			}
		}
		if o.ttl > 0 && (ttl == 0 || o.ttl < ttl) {
			ttl = o.ttl
		}
	}
	if len(out) == 0 {
		if notFound == 2 {
			return nil, 0, errors.New("doh: NXDOMAIN")
		}
		if lastErr != nil {
			return nil, 0, lastErr
		}
		if ok > 0 {
			return nil, 0, errNoHome
		}
		return nil, 0, errors.New("doh: empty answer")
	}
	return out, ttl, nil
}

func (r *Cloud) askType(ctx context.Context, s int, host string, qt dnsmessage.Type) ([]netip.Addr, time.Duration, string, error) {
	name, err := dnsmessage.NewName(host + ".")
	if err != nil {
		return nil, 0, "", err
	}
	pad := (padBlock - (12+len(host)+2+4+11+4)%padBlock) % padBlock
	var opt dnsmessage.ResourceHeader
	opt.SetEDNS0(1232, dnsmessage.RCodeSuccess, false)
	b := dnsmessage.NewBuilder(nil, dnsmessage.Header{RecursionDesired: true})
	b.StartQuestions()
	b.Question(dnsmessage.Question{Name: name, Type: qt, Class: dnsmessage.ClassINET})
	b.StartAdditionals()
	b.OPTResource(opt, dnsmessage.OPTResource{Options: []dnsmessage.Option{{Code: 12, Data: make([]byte, pad)}}})
	msg, err := b.Finish()
	if err != nil {
		return nil, 0, "", err
	}
	u, err := url.Parse(r.servers[s])
	if err != nil {
		return nil, 0, "", errors.New("doh: invalid resolver address")
	}
	q := u.Query()
	q.Set("dns", base64.RawURLEncoding.EncodeToString(msg))
	u.RawQuery = q.Encode()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
	if err != nil {
		return nil, 0, "", errors.New("doh: invalid resolver address")
	}
	req.Header.Set("Accept", "application/dns-message")
	resp, err := r.hc.Do(req)
	if err != nil {
		// net/http wraps the complete resolver URL (including the query and
		// any resolver token). Do not propagate that URL to core logs.
		var requestErr *url.Error
		if errors.As(err, &requestErr) {
			err = requestErr.Err
		}
		return nil, 0, "", fmt.Errorf("doh: request failed: %w", err)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	if err != nil {
		return nil, 0, "", err
	}
	if resp.StatusCode != http.StatusOK {
		return nil, 0, "", errors.New("doh: " + resp.Status)
	}
	var p dnsmessage.Parser
	h, err := p.Start(body)
	if err != nil {
		return nil, 0, "", err
	}
	if !h.Response || h.ID != 0 {
		return nil, 0, "", errors.New("doh: bad response header")
	}
	if h.RCode == dnsmessage.RCodeNameError {
		return nil, 0, "NXDOMAIN", nil
	}
	if h.RCode != dnsmessage.RCodeSuccess {
		return nil, 0, "", errors.New("doh: " + h.RCode.String())
	}
	if err := p.SkipAllQuestions(); err != nil {
		return nil, 0, "", err
	}
	var ips []netip.Addr
	ttl := maxTTL
	for {
		rh, err := p.AnswerHeader()
		if err != nil {
			if errors.Is(err, dnsmessage.ErrSectionDone) {
				break
			}
			return nil, 0, "", err
		}
		if rh.Type != qt {
			if err := p.SkipAnswer(); err != nil {
				return nil, 0, "", err
			}
			continue
		}
		if qt == dnsmessage.TypeA {
			a, err := p.AResource()
			if err != nil {
				return nil, 0, "", err
			}
			ips = append(ips, netip.AddrFrom4(a.A))
		} else {
			a, err := p.AAAAResource()
			if err != nil {
				return nil, 0, "", err
			}
			ips = append(ips, netip.AddrFrom16(a.AAAA))
		}
		ttl = min(ttl, time.Duration(rh.TTL)*time.Second)
	}
	return ips, ttl, "", nil
}
