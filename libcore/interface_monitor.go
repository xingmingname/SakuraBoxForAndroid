package libcore

import (
	"encoding/json"
	"fmt"
	"net"
	"net/netip"
	"reflect"
	"sync"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/control"
	"github.com/sagernet/sing/common/x/list"
)

type androidInterfaceSnapshot struct {
	Network         int      `json:"network"`
	Index           int      `json:"index"`
	Name            string   `json:"name"`
	MTU             int      `json:"mtu"`
	Type            string   `json:"type"`
	Metered         bool     `json:"metered"`
	Addresses       []string `json:"addresses"`
	DNSServers      []string `json:"dns_servers"`
	Gateways        []string `json:"gateways"`
	HardwareAddress string   `json:"hardware_address"`
}

type platformInterfaceMonitor struct {
	mu           sync.Mutex
	snapshot     *androidInterfaceSnapshot
	current      *adapter.NetworkInterface
	callbacks    list.List[tun.DefaultInterfaceUpdateCallback]
	myInterfaces []string
	closed       bool
}

var _ tun.DefaultInterfaceMonitor = (*platformInterfaceMonitor)(nil)

func (m *platformInterfaceMonitor) Start() error { return nil }

func (m *platformInterfaceMonitor) Close() error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.closed = true
	m.snapshot = nil
	m.current = nil
	m.myInterfaces = nil
	return nil
}

func (m *platformInterfaceMonitor) DefaultInterface() *control.Interface {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.current == nil {
		return nil
	}
	result := m.current.Interface
	return &result
}

// Only Android's selected physical interface has reliable transport metadata.
// Explicit interface-name resolution can still use the core's normal finder.
func (m *platformInterfaceMonitor) networkInterfaces() []adapter.NetworkInterface {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.current == nil {
		return nil
	}
	return []adapter.NetworkInterface{*m.current}
}

func (m *platformInterfaceMonitor) OverrideAndroidVPN() bool { return false }
func (m *platformInterfaceMonitor) AndroidVPNEnabled() bool  { return false }

func (m *platformInterfaceMonitor) RegisterCallback(callback tun.DefaultInterfaceUpdateCallback) *list.Element[tun.DefaultInterfaceUpdateCallback] {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.callbacks.PushBack(callback)
}

func (m *platformInterfaceMonitor) UnregisterCallback(element *list.Element[tun.DefaultInterfaceUpdateCallback]) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if element != nil {
		m.callbacks.Remove(element)
	}
}

func (m *platformInterfaceMonitor) RegisterMyInterface(name string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, current := range m.myInterfaces {
		if current == name {
			return
		}
	}
	m.myInterfaces = append(m.myInterfaces, name)
}

func (m *platformInterfaceMonitor) MyInterfaces() []string {
	m.mu.Lock()
	defer m.mu.Unlock()
	return append([]string(nil), m.myInterfaces...)
}

func parseAndroidInterfaceSnapshot(raw string) (*androidInterfaceSnapshot, *adapter.NetworkInterface, error) {
	if raw == "" {
		return nil, nil, nil
	}
	var snapshot androidInterfaceSnapshot
	if err := json.Unmarshal([]byte(raw), &snapshot); err != nil {
		return nil, nil, err
	}
	if snapshot.Index <= 0 || snapshot.Name == "" {
		return nil, nil, fmt.Errorf("invalid Android default interface")
	}
	var networkType C.InterfaceType
	switch snapshot.Type {
	case "wifi":
		networkType = C.InterfaceTypeWIFI
	case "cellular":
		networkType = C.InterfaceTypeCellular
	case "ethernet":
		networkType = C.InterfaceTypeEthernet
	default:
		networkType = C.InterfaceTypeOther
	}
	intf := &adapter.NetworkInterface{
		Interface: control.Interface{
			Index: snapshot.Index,
			Name:  snapshot.Name,
			MTU:   snapshot.MTU,
			Flags: net.FlagUp | net.FlagRunning,
		},
		Type:       networkType,
		Expensive:  snapshot.Metered,
		DNSServers: snapshot.DNSServers,
	}
	if snapshot.HardwareAddress != "" {
		intf.HardwareAddr, _ = net.ParseMAC(snapshot.HardwareAddress)
	}
	for _, value := range snapshot.Addresses {
		if address, err := netip.ParsePrefix(value); err == nil {
			intf.Addresses = append(intf.Addresses, address)
		}
	}
	for _, value := range snapshot.Gateways {
		if address, err := netip.ParseAddr(value); err == nil {
			intf.Gateways = append(intf.Gateways, address.Unmap().WithZone(""))
		}
	}
	return &snapshot, intf, nil
}

// update publishes a fresh interface before any observer can see the change.
// The BoxInstance lifecycle serializes delivery against Start and Close.
func (m *platformInterfaceMonitor) update(snapshot *androidInterfaceSnapshot, intf *adapter.NetworkInterface) (changed, networkChanged bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.closed || reflect.DeepEqual(snapshot, m.snapshot) {
		return false, false
	}
	if snapshot != nil {
		for _, name := range m.myInterfaces {
			if snapshot.Name == name {
				return false, false
			}
		}
	}
	previous := m.snapshot
	m.snapshot = snapshot
	m.current = intf
	networkChanged = previous == nil || snapshot == nil || previous.Network != snapshot.Network ||
		previous.Name != snapshot.Name || previous.Index != snapshot.Index
	return true, networkChanged
}

func (m *platformInterfaceMonitor) notify() {
	m.mu.Lock()
	callbacks := m.callbacks.Array()
	var intf *control.Interface
	if m.current != nil {
		copy := m.current.Interface
		intf = &copy
	}
	m.mu.Unlock()
	for _, callback := range callbacks {
		callback(intf, 0)
	}
}
