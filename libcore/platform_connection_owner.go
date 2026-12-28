package libcore

import (
	"libcore/procfs"
	"net/netip"
	"syscall"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/process"
	N "github.com/sagernet/sing/common/network"
)

func (*boxPlatformInterfaceWrapper) UsePlatformConnectionOwnerFinder() bool { return true }
func (*boxPlatformInterfaceWrapper) FindConnectionOwner(request *adapter.FindConnectionOwnerRequest) (*adapter.ConnectionOwner, error) {
	var uid int32
	if useProcfs {
		network := N.NetworkTCP
		if request.IpProtocol == syscall.IPPROTO_UDP {
			network = N.NetworkUDP
		}
		sourceAddress, err := netip.ParseAddr(request.SourceAddress)
		if err != nil {
			return nil, err
		}
		destinationAddress, err := netip.ParseAddr(request.DestinationAddress)
		if err != nil {
			return nil, err
		}
		source := netip.AddrPortFrom(sourceAddress, uint16(request.SourcePort))
		destination := netip.AddrPortFrom(destinationAddress, uint16(request.DestinationPort))
		uid = procfs.ResolveSocketByProcSearch(network, source, destination)
		if uid == -1 {
			return nil, process.ErrNotFound
		}
	} else {
		var err error
		uid, err = intfBox.FindConnectionOwner(request.IpProtocol, request.SourceAddress, request.SourcePort, request.DestinationAddress, request.DestinationPort)
		if err != nil {
			return nil, err
		}
	}
	owner := &adapter.ConnectionOwner{UserId: uid}
	if packageName, err := intfBox.PackageNameByUid(uid); err == nil && packageName != "" {
		owner.AndroidPackageNames = []string{packageName}
	}
	return owner, nil
}
