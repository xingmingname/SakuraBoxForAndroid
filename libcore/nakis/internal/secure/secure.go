package secure

import (
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"strings"
)

type ClientKit struct {
	ServerName string
	Pins       []string
	ECHConfig  string
}

func Pin(cert *x509.Certificate) string {
	sum := sha256.Sum256(cert.RawSubjectPublicKeyInfo)
	return hex.EncodeToString(sum[:])
}

func CleanPin(p string) (string, error) {
	p = strings.ToLower(strings.ReplaceAll(strings.TrimSpace(p), ":", ""))
	if raw, err := hex.DecodeString(p); err != nil || len(raw) != sha256.Size {
		return "", fmt.Errorf("pin %q is not a sha256 hex digest", p)
	}
	return p, nil
}

func ClientTLS(o ClientKit) (*tls.Config, error) {
	cfg := &tls.Config{
		ServerName:         o.ServerName,
		MinVersion:         tls.VersionTLS13,
		NextProtos:         []string{"http/1.1"},
		ClientSessionCache: tls.NewLRUClientSessionCache(64),
	}
	if o.ECHConfig != "" {
		list, err := base64.StdEncoding.DecodeString(o.ECHConfig)
		if err != nil {
			return nil, fmt.Errorf("ech_config: %w", err)
		}
		if o.ServerName == "" {
			return nil, errors.New("ech needs sni: the real server name that travels inside the encrypted hello")
		}
		cfg.EncryptedClientHelloConfigList = list
	}
	if len(o.Pins) == 0 {
		if o.ServerName == "" {
			return nil, errors.New("tls needs sni or tls_pins")
		}
		return cfg, nil
	}
	pins := make(map[string]struct{}, len(o.Pins))
	for _, p := range o.Pins {
		n, err := CleanPin(p)
		if err != nil {
			return nil, err
		}
		pins[n] = struct{}{}
	}
	cfg.InsecureSkipVerify = true
	cfg.VerifyPeerCertificate = func(raw [][]byte, _ [][]*x509.Certificate) error {
		if len(raw) == 0 {
			return errors.New("server sent no certificate")
		}
		leaf, err := x509.ParseCertificate(raw[0])
		if err != nil {
			return err
		}
		if _, ok := pins[Pin(leaf)]; !ok {
			return errors.New("server certificate does not match any tls_pins entry")
		}
		return nil
	}
	return cfg, nil
}
