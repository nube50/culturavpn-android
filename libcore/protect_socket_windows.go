package libcore

import "errors"

// Windows has no SCM_RIGHTS fd-passing protect socket; the caller ignores this.
func sendFdToProtect(fd int, path string) error {
	return errors.New("protect: unsupported on windows")
}
