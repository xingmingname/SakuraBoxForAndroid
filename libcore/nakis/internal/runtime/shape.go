package runtime

import (
	"context"
	"net"
	"time"

	"libcore/nakis/internal/autotune"
	"libcore/nakis/internal/config"
	"libcore/nakis/internal/doh"
	"libcore/nakis/internal/nmux"
	"libcore/nakis/internal/scheduler"
)

const (
	DefaultDialTimeout      = 8 * time.Second
	handshakeTimeoutDefault = 10 * time.Second
	poolLoDefault           = 2
	poolMaxAgeDefault       = 45 * time.Second
	poolWarmIdle            = 1
	DefaultKeepalive        = 15 * time.Second
	halfCloseDefault        = 120 * time.Second
	writeTimeoutDefault     = 30 * time.Second
	acquireTimeoutDefault   = 10 * time.Second
)

func buildMuxOptions(up bool, maxStreams, window, maxWindow, sendPack, sendTail int, shapeUp [][2]int, tuner *autotune.Tuner) nmux.Tune {
	base := sendPack
	if base <= 0 {
		if up {
			base = 20 << 10
		} else {
			base = 32 << 10
		}
	}
	base = clampInt(base, 1024, 65535)
	lim := autotune.LimitsFor(base, window, maxWindow, maxStreams)
	o := scheduler.HomeTune()
	o.FloorBatch = lim.BatchMin
	o.CeilBatch = lim.BatchMax
	o.StartBatch = clampInt(base*3/4, lim.BatchMin, base)
	o.MinFrame = lim.FrameMin
	o.MaxFrame = lim.FrameMax
	o.MinDelay = lim.DelayMin
	o.MaxDelay = lim.DelayMax
	o.Pack = base
	o.Tail = sendTail
	o.Window = window
	o.MaxWindow = maxWindow
	o.MaxStreams = maxStreams
	o.Tuner = tuner
	if len(shapeUp) > 0 {
		o.Shape = scheduler.ShapeFromPairs(shapeUp)
	} else {
		o.Shape = scheduler.DefaultShape(up)
	}
	return nmux.Tune{
		Pacer:            o,
		WriteTimeout:     writeTimeoutDefault,
		InitialWindow:    window,
		MaxWindow:        maxWindow,
		TickMin:          3 * time.Second,
		ProbeAfter:       DefaultKeepalive,
		SilentPing:       2 * DefaultKeepalive,
		PongTimeout:      10 * time.Second,
		HalfCloseTimeout: halfCloseDefault,
	}
}

func clampInt(v, lo, hi int) int {
	if v < lo {
		return lo
	}
	if v > hi {
		return hi
	}
	return v
}

func clientMuxOptions(cfg config.Client, tuner *autotune.Tuner) nmux.Tune {
	return buildMuxOptions(true, cfg.MaxStreams, cfg.Window, cfg.MaxWindow, cfg.SendPack, cfg.SendTail, cfg.ShapeUp, tuner)
}

func dohLookup(r *doh.Cloud) func(context.Context, string) ([]net.IPAddr, error) {
	return func(ctx context.Context, host string) ([]net.IPAddr, error) {
		addrs, err := r.Lookup(ctx, host)
		if err != nil {
			return nil, err
		}
		out := make([]net.IPAddr, 0, len(addrs))
		for _, a := range addrs {
			out = append(out, net.IPAddr{IP: net.IP(a.AsSlice())})
		}
		return out, nil
	}
}
