package proxy

import (
	"sync"

	"github.com/metacubex/mihomo/listener/http"
	"github.com/metacubex/mihomo/tunnel"
)

var listener *http.Listener
var ephemeral bool
var lock sync.Mutex

func Start(listen string) (listenAt string, err error) {
	lock.Lock()
	defer lock.Unlock()

	stopLocked()

	listener, err = http.NewWithAuthenticate(listen, tunnel.Tunnel, false)
	if err == nil {
		listenAt = listener.Address()
		ephemeral = false
	}

	return
}

func Stop() {
	lock.Lock()
	defer lock.Unlock()

	stopLocked()
}

// StartEphemeral returns the address of the existing local HTTP proxy listener
// (started by TunModule for the system proxy) or starts one on `listen` when
// none is running. Listeners started this way are closed by StopEphemeral;
// the TunModule owned listener is left untouched.
func StartEphemeral(listen string) (listenAt string, err error) {
	lock.Lock()
	defer lock.Unlock()

	if listener != nil {
		return listener.Address(), nil
	}

	l, err := http.NewWithAuthenticate(listen, tunnel.Tunnel, false)
	if err != nil {
		return "", err
	}

	listener = l
	ephemeral = true

	return listener.Address(), nil
}

// StopEphemeral closes the listener only if it was started by StartEphemeral.
func StopEphemeral() {
	lock.Lock()
	defer lock.Unlock()

	if !ephemeral {
		return
	}

	stopLocked()
	ephemeral = false
}

func stopLocked() {
	if listener != nil {
		listener.Close()
	}

	listener = nil
}
