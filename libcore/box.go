package libcore

import (
	"context"
	"errors"
	"fmt"
	"io"
	"libcore/device"
	"sync"
	"sync/atomic"

	"github.com/matsuridayo/libneko/protect_server"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/certificate"
	"github.com/sagernet/sing-box/boxapi"
	"github.com/sagernet/sing-box/protocol/group"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/trafficcontrol"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"
)

func init() {
	dialer.DoNotSelectInterface = true
}

var mainInstance atomic.Pointer[BoxInstance]
var mainAccess sync.Mutex

type BoxInstance struct {
	access sync.Mutex

	*box.Box
	ctx     context.Context
	cancel  context.CancelFunc
	state   int
	started bool

	profileStats   *ProfileTrafficStats
	v2api          *boxapi.SbV2rayServer
	selector       *group.Selector
	pauseManager   pause.Manager
	trafficTracker *trafficcontrol.Manager
}

func NewSingBoxInstance(config string, localTransport LocalDNSTransport) (b *BoxInstance, err error) {
	defer device.DeferPanicToError("NewSingBoxInstance", func(err_ error) { err = err_ })
	return newSingBoxInstance(config, localTransport, &boxPlatformInterfaceWrapper{interfaceMonitor: new(platformInterfaceMonitor)})
}

func newSingBoxInstance(config string, localTransport LocalDNSTransport, platform adapter.PlatformInterface) (b *BoxInstance, err error) {
	// create box context
	ctx, cancel := context.WithCancel(context.Background())
	defer func() {
		if b == nil {
			cancel()
		}
	}()
	ctx = box.Context(ctx,
		nekoboxAndroidInboundRegistry(), nekoboxAndroidOutboundRegistry(), nekoboxAndroidEndpointRegistry(),
		nekoboxAndroidDNSTransportRegistry(localTransport), nekoboxAndroidServiceRegistry(), certificate.NewRegistry(),
	)
	ctx = service.ContextWithDefaultRegistry(ctx)
	service.MustRegister[adapter.PlatformInterface](ctx, platform)

	// parse options
	var options option.Options
	configBytes, sniffOverrides, err := prepareConfig(config)
	if err != nil {
		return nil, fmt.Errorf("migrate config: %w", err)
	}
	err = options.UnmarshalJSONContext(ctx, configBytes)
	if err != nil {
		return nil, fmt.Errorf("decode config: %v", err)
	}
	if err = validateSudokuResources(options); err != nil {
		return nil, err
	}
	// Test-only isolation policy: check final options before constructing any
	// dialers or auxiliary clients. The main VPN keeps its original behavior.
	if _, independentTest := platform.(*testPlatformInterface); independentTest {
		if err = validateTestNetworkConfig(options); err != nil {
			return nil, err
		}
	}

	// create box
	instance, err := box.New(box.Options{
		Options:           options,
		Context:           ctx,
		PlatformLogWriter: boxPlatformLogWriter,
	})
	if err != nil {
		cancel()
		return nil, fmt.Errorf("create service: %v", err)
	}
	if err = applySniffOverrides(instance.Router().Rules(), sniffOverrides); err != nil {
		instance.Close()
		return nil, err
	}

	b = &BoxInstance{
		Box:            instance,
		ctx:            ctx,
		cancel:         cancel,
		pauseManager:   service.FromContext[pause.Manager](ctx),
		trafficTracker: service.PtrFromContext[trafficcontrol.Manager](ctx),
	}

	// selector
	if proxy, ok := b.Outbound().Outbound("proxy"); ok {
		if selector, ok := proxy.(*group.Selector); ok {
			b.selector = selector
		}
	}

	return b, nil
}

func (b *BoxInstance) Start() (err error) {
	b.access.Lock()
	defer b.access.Unlock()

	defer device.DeferPanicToError("box.Start", func(err_ error) { err = err_ })

	if b.state == 0 {
		b.state = 1
		err = b.Box.Start()
		b.started = err == nil
		return err
	}
	return errors.New("already started")
}

func (b *BoxInstance) Close() (err error) {
	b.access.Lock()
	defer b.access.Unlock()

	defer device.DeferPanicToError("box.Close", func(err_ error) { err = err_ })

	// no double close
	if b.state == 2 {
		return nil
	}
	b.state = 2

	// clear main instance
	mainAccess.Lock()
	if mainInstance.CompareAndSwap(b, nil) {
		goServeProtect(false)
	}
	mainAccess.Unlock()

	// close box
	if b.cancel != nil {
		b.cancel()
	}
	if b.Box != nil {
		b.Box.Close()
	}

	return nil
}

func (b *BoxInstance) SetAsMain() {
	b.access.Lock()
	defer b.access.Unlock()
	if b.state == 2 {
		return
	}
	mainAccess.Lock()
	defer mainAccess.Unlock()
	mainInstance.Store(b)
	goServeProtect(true)
}

func (b *BoxInstance) DashboardSelectedOutbound() string {
	if b.selector == nil {
		return ""
	}
	return b.selector.Now()
}

func (b *BoxInstance) SelectOutbound(tag string) bool {
	if b.selector != nil {
		return b.selector.SelectOutbound(tag)
	}
	return false
}

var protectCloser io.Closer

func goServeProtect(start bool) {
	if protectCloser != nil {
		protectCloser.Close()
		protectCloser = nil
	}
	if start {
		protectCloser = protect_server.ServeProtectWithError("protect_path", false, 0, func(fd int) error {
			return intfBox.AutoDetectInterfaceControl(int32(fd))
		})
	}
}
