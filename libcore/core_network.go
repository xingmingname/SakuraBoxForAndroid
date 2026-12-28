package libcore

import "log"

func ResetAllConnections(system bool) {
	if system {
		if instance := mainInstance.Load(); instance != nil {
			instance.resetNetwork()
		}
	} else {
		log.Println("TODO: Reset user connections")
	}
}

// Serialize the core's full reset with Start/Close. In particular, a main
// instance can be published before Start, and a queued callback can outlive it.
func (b *BoxInstance) resetNetwork() {
	b.access.Lock()
	defer b.access.Unlock()
	if b.state != 1 || !b.started || b.Box == nil || b.ctx == nil || b.ctx.Err() != nil {
		return
	}
	// The locked core closes its ConnectionManager, notifies protocol/inbound/
	// endpoint listeners, then resets router caches. Do not close trackers again.
	b.Box.Network().ResetNetwork(b.ctx)
	log.Println("Reset sing-box connections and network state done")
}

// UpdateDefaultInterface supplies an Android ConnectivityManager snapshot for
// this instance only. An empty snapshot means Android reported no network.
func (b *BoxInstance) UpdateDefaultInterface(raw string, resetConnections bool) error {
	b.access.Lock()
	defer b.access.Unlock()
	if b.state == 2 || b.ctx.Err() != nil {
		return nil
	}
	networkManager := b.Box.Network()
	monitor, ok := networkManager.InterfaceMonitor().(*platformInterfaceMonitor)
	if !ok {
		return nil
	}
	snapshot, intf, err := parseAndroidInterfaceSnapshot(raw)
	if err != nil {
		return err
	}
	changed, networkChanged := monitor.update(snapshot, intf)
	if !changed {
		return nil
	}
	if err = networkManager.UpdateInterfaces(); err != nil {
		return err
	}
	if !b.started || !networkChanged {
		return nil
	}
	if resetConnections {
		monitor.notify()
	} else if snapshot == nil {
		// A native interface notification always resets connections once the
		// network returns. Respect the user's reset preference while still
		// supplying fresh metadata and allowing URLTest to resume.
		b.pauseManager.NetworkPause()
	} else {
		b.pauseManager.NetworkWake()
	}
	return nil
}

func (b *BoxInstance) Sleep() {
	if b.pauseManager != nil {
		b.pauseManager.DevicePause()
	}
	// _ = b.Box.Router().ResetNetwork()
}

func (b *BoxInstance) Wake() {
	if b.pauseManager != nil {
		b.pauseManager.DeviceWake()
	}
}
