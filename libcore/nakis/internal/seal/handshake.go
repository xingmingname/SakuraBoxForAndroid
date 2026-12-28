package seal

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"errors"
	"fmt"
	"io"
	"net"
	"time"

	"libcore/nakis/internal/paw"
)

const DefaultHandshakeTimeout = 10 * time.Second

var timeNow = time.Now

type Call struct {
	Key     paw.Key
	Timeout time.Duration
}

func sealPads(dst []byte, pads ...[]byte) []byte {
	for _, p := range pads {
		if len(p) > 0xff {
			p = p[:0xff]
		}
		dst = append(dst, byte(len(p)))
		dst = append(dst, p...)
	}
	return dst
}

func makeTranscript(magic [magicSize]byte, epoch uint64, session [sessionSize]byte, cnonce, snonce [nonceSize]byte, pads ...[]byte) []byte {
	eb := epochBytes(epoch)
	t := make([]byte, 0, magicSize+epochSize+sessionSize+nonceSize+nonceSize+64)
	t = append(t, magic[:]...)
	t = append(t, eb[:]...)
	t = append(t, session[:]...)
	t = append(t, cnonce[:]...)
	t = append(t, snonce[:]...)
	return sealPads(t, pads...)
}

func randomBytes(dst []byte) error {
	_, err := rand.Read(dst)
	return err
}

func handshakeDeadline(ctx context.Context, raw net.Conn, timeout time.Duration) func() {
	if timeout <= 0 {
		timeout = DefaultHandshakeTimeout
	}
	deadline := time.Now().Add(timeout)
	if d, ok := ctx.Deadline(); ok && d.Before(deadline) {
		deadline = d
	}
	_ = raw.SetDeadline(deadline)
	done := make(chan struct{})
	exited := make(chan struct{})
	go func() {
		defer close(exited)
		select {
		case <-ctx.Done():
			_ = raw.SetDeadline(time.Now())
		case <-done:
		}
	}()
	return func() {
		close(done)
		<-exited
		_ = raw.SetDeadline(time.Time{})
	}
}

func readExact(raw net.Conn, dst []byte) error {
	if _, err := io.ReadFull(raw, dst); err != nil {
		return fmt.Errorf("seal handshake: %w", err)
	}
	return nil
}

func writeExact(raw net.Conn, src []byte) error {
	if err := writeAll(raw, src); err != nil {
		return fmt.Errorf("seal handshake: %w", err)
	}
	return nil
}

func clientHandshake(ctx context.Context, raw net.Conn, timeout time.Duration, authKey [32]byte) ([32]byte, error) {
	var zero [32]byte
	if err := ctx.Err(); err != nil {
		return zero, err
	}
	stop := handshakeDeadline(ctx, raw, timeout)
	defer stop()

	epoch := epochOf(timeNow())
	ek := epochKey(authKey, epoch)
	var magic [magicSize]byte
	if err := randomBytes(magic[:]); err != nil {
		return zero, err
	}
	var session [sessionSize]byte
	if err := randomBytes(session[:]); err != nil {
		return zero, err
	}
	var cnonce [nonceSize]byte
	if err := randomBytes(cnonce[:]); err != nil {
		return zero, err
	}
	empty := [nonceSize]byte{}
	helloPad := padBytes(maxHandshakePad)
	clientTranscript := makeTranscript(magic, epoch, session, cnonce, empty, helloPad)
	helloProof := hmacProof(authKey, labelHello, clientTranscript)
	eb := epochBytes(epoch)
	hello := make([]byte, 0, helloHeadSize+helloBodySize+1+len(helloPad))
	hello = append(hello, magic[:]...)
	hello = append(hello, eb[:]...)
	hello = append(hello, session[:]...)
	hello = append(hello, cnonce[:]...)
	hello = append(hello, helloProof[:]...)
	hello = append(hello, byte(len(helloPad)))
	hello = append(hello, helloPad...)
	if err := writeExact(raw, hello); err != nil {
		return zero, err
	}

	var reply [replyHeadSize]byte
	if err := readExact(raw, reply[:]); err != nil {
		return zero, err
	}
	if reply[0] != 0 {
		return zero, ErrAuth
	}
	var snonce [nonceSize]byte
	copy(snonce[:], reply[1:1+nonceSize])
	serverProof := reply[1+nonceSize:]
	replyPad, err := readPad(raw, maxHandshakePad)
	if err != nil {
		return zero, err
	}
	transcript := makeTranscript(magic, epoch, session, cnonce, snonce, helloPad, replyPad)
	wantReply := hmacProof(authKey, labelReply, transcript)
	if subtle.ConstantTimeCompare(serverProof, wantReply[:]) != 1 {
		return zero, ErrAuth
	}

	confirmPad := padBytes(maxHandshakePad)
	sealed := makeTranscript(magic, epoch, session, cnonce, snonce, helloPad, replyPad, confirmPad)
	confirm := hmacProof(authKey, labelConfirm, sealed)
	msg := make([]byte, 0, confirmSize+1+len(confirmPad))
	msg = append(msg, confirm[:]...)
	msg = append(msg, byte(len(confirmPad)))
	msg = append(msg, confirmPad...)
	if err := writeExact(raw, msg); err != nil {
		return zero, err
	}
	return deriveHandshakeKey(ek, sealed), nil
}

func Dial(ctx context.Context, dial func(context.Context) (net.Conn, error), cfg Call) (net.Conn, error) {
	if dial == nil {
		return nil, errors.New("seal: nil dialer")
	}
	authKey, err := makeAuthKey(cfg.Key)
	if err != nil {
		return nil, err
	}
	raw, err := dial(ctx)
	if err != nil {
		return nil, err
	}
	k0, err := clientHandshake(ctx, raw, cfg.Timeout, authKey)
	if err != nil {
		_ = raw.Close()
		return nil, err
	}
	return newConn(raw, k0, true), nil
}
