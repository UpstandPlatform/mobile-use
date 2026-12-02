package connector

import (
	"errors"
	"testing"

	"mobile-use/internal/wire"
)

func TestAndroidDisplayFocus(t *testing.T) {
	const prefix = "Physical size: 1080x2400\n"
	tests := []struct {
		name, windows, app, errorCode string
		locked                        bool
	}{
		{"activity", "  mCurrentFocus=Window{abc u0 org.mobileuse.fixture/.Main}\n", "org.mobileuse.fixture", "", false},
		{"popup", "  mCurrentFocus=Window{abc u0 PopupWindow:123def}\n  mFocusedApp=ActivityRecord{def u0 org.mobileuse.fixture/.Main t1}\n", "org.mobileuse.fixture", "", false},
		{"transition", "  mCurrentFocus=null\n  mFocusedApp=ActivityRecord{def u0 org.mobileuse.fixture/.Main t1}\n", "", "DEVICE_TRANSITION", false},
		{"locked", "  mCurrentFocus=Window{abc u0 NotificationShade}\n", "", "", true},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			display, err := androidDisplay(prefix + tt.windows)
			var fault *wire.Fault
			if tt.errorCode != "" {
				if !errors.As(err, &fault) || fault.Code != tt.errorCode {
					t.Fatalf("got %v, want %s", err, tt.errorCode)
				}
			} else if err != nil || display.AppID != tt.app || display.Locked != tt.locked {
				t.Fatalf("got %+v, %v", display, err)
			}
		})
	}
}
