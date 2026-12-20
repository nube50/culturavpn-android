package libcore

import "testing"

// The mssClamp profile knob must not only stop the detector — turning it off
// has to lift an already-active clamp, else "off" leaves every new dial pinned
// to a reduced MSS until the TTL. And re-enabling must not resurrect the old
// clamp value.
func TestSetMSSDetectorLiftsActiveClamp(t *testing.T) {
	defer func() {
		mssDetectorOff.Store(false)
		mssClamp.Store(0)
		mssClampSetAt.Store(0)
	}()

	y := &YggdrasilInstance{} // nil yggCore: the re-dial kick is skipped

	mssClamp.Store(1400)
	mssClampSetAt.Store(1)
	y.SetMSSDetector(false)
	if !mssDetectorOff.Load() {
		t.Error("detector still enabled after SetMSSDetector(false)")
	}
	if got := mssClamp.Load(); got != 0 {
		t.Errorf("active clamp not lifted: mssClamp = %d, want 0", got)
	}
	if mssClampSetAt.Load() != 0 {
		t.Error("mssClampSetAt not cleared")
	}

	y.SetMSSDetector(true)
	if mssDetectorOff.Load() {
		t.Error("detector still disabled after SetMSSDetector(true)")
	}
	if got := mssClamp.Load(); got != 0 {
		t.Errorf("re-enable resurrected a clamp: mssClamp = %d, want 0", got)
	}
}
