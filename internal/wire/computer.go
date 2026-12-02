package wire

import (
	"fmt"
	"slices"
	"strings"
	"time"
)

const ComputerTimeout = 20 * time.Second

type Viewport struct {
	Width  int `json:"width" jsonschema:"Width of the screenshot image in pixels"`
	Height int `json:"height" jsonschema:"Height of the screenshot image in pixels"`
}

type ComputerFrame struct {
	FrameID string `json:"frame_id" jsonschema:"Frame ID from the preceding screenshot"`
	Viewport
}

type ComputerRequest struct {
	Frame   *ComputerFrame   `json:"frame,omitempty" jsonschema:"Required for actions that change the device. Copy frame_id, width, and height from the previous screenshot."`
	Actions []ComputerAction `json:"actions" jsonschema:"Up to 8 ordered actions. Use an empty array or screenshot to observe. Keep batches short and review the screen between changes."`
	Tree    bool             `json:"tree,omitempty" jsonschema:"Also include the accessibility tree if the session grants ui_tree."`
}

type PixelPoint struct {
	X *int `json:"x,omitempty" jsonschema:"Horizontal pixel coordinate from the left edge"`
	Y *int `json:"y,omitempty" jsonschema:"Vertical pixel coordinate from the top edge"`
}

type ComputerAction struct {
	Type string `json:"type" jsonschema:"click, double_click, drag, scroll, keypress, type, wait, or screenshot; move requires a mouse and is unsupported"`
	PixelPoint
	Button  string       `json:"button,omitempty" jsonschema:"Use left for a finger tap"`
	Path    []PixelPoint `json:"path,omitempty" jsonschema:"Continuous drag path of 2 to 100 {x,y} pixel points"`
	Keys    []string     `json:"keys,omitempty" jsonschema:"One supported key for keypress, such as ENTER, BACKSPACE, TAB, ESC, UP, DOWN or phone navigation key back, home, overview"`
	ScrollX *int         `json:"scroll_x,omitempty" jsonschema:"Horizontal scroll distance in pixels; positive scrolls to the right"`
	ScrollY *int         `json:"scroll_y,omitempty" jsonschema:"Vertical scroll distance in pixels; positive scrolls down"`
	Text    string       `json:"text,omitempty" jsonschema:"Text to type into the focused field"`
}

type ComputerProgress struct {
	Completed   int  `json:"completed"`
	FailedIndex *int `json:"failed_index,omitempty"`
}

func (v Viewport) valid() bool {
	return v.Width >= 1 && v.Width <= 10000 && v.Height >= 1 && v.Height <= 10000
}

func (p PixelPoint) normalized(v Viewport) (*Point, error) {
	if p.X == nil || p.Y == nil || *p.X < 0 || *p.X >= v.Width || *p.Y < 0 || *p.Y >= v.Height {
		return nil, Error("INVALID_COORDINATE", "Choose a point inside the current screenshot.", 400)
	}
	// The center of the pixel survives conversion to connector coordinates without rounding down a pixel.
	return &Point{X: (float64(*p.X) + 0.5) / float64(v.Width), Y: (float64(*p.Y) + 0.5) / float64(v.Height)}, nil
}

func (r *ComputerRequest) required(id string) ([]Capability, error) {
	if r == nil || r.Actions == nil || len(r.Actions) > 8 || r.Frame != nil && (!ValidID(r.Frame.FrameID) || !r.Frame.Viewport.valid()) {
		return nil, Error("INVALID_COMPUTER_REQUEST", "Provide an actions array of up to eight steps and a valid screenshot frame for device input.", 400)
	}
	caps := []Capability{Screen}
	if r.Tree {
		caps = append(caps, Tree)
	}
	for index, step := range r.Actions {
		action, err := step.Action(r.Frame)
		if err == nil && action != nil {
			var required []Capability
			required, err = (Operation{ID: id, Kind: "act", Action: action}).Required()
			for _, capability := range required {
				if !slices.Contains(caps, capability) {
					caps = append(caps, capability)
				}
			}
		}
		if err != nil {
			fault := Public(err)
			return nil, Error(fault.Code, fmt.Sprintf("Action %d: %s", index, fault.Message), fault.Status)
		}
	}
	return caps, nil
}

// Action maps the computer action to the existing normalized mobile input.
func (s ComputerAction) Action(frame *ComputerFrame) (*Action, error) {
	invalid := Error("INVALID_COMPUTER_ACTION", "The computer action arguments are invalid.", 400)
	unsupported := Error("UNSUPPORTED_COMPUTER_ACTION", "Touchscreens support primary taps and individual supported keys. Pointer hover, alternate mouse buttons and modifier combinations are unavailable.", 422)
	if s.Type == "move" || s.Button != "" && s.Button != "left" || len(s.Keys) > 0 && s.Type != "keypress" || len(s.Keys) > 1 {
		return nil, unsupported
	}
	if (s.X != nil || s.Y != nil) && !slices.Contains([]string{"click", "double_click", "scroll"}, s.Type) ||
		s.Button != "" && s.Type != "click" || len(s.Path) != 0 && s.Type != "drag" ||
		(s.ScrollX != nil || s.ScrollY != nil) && s.Type != "scroll" || s.Text != "" && s.Type != "type" {
		return nil, invalid
	}
	if s.Type == "wait" || s.Type == "screenshot" {
		return nil, nil
	}
	if frame == nil {
		return nil, Error("FRAME_REQUIRED", "Capture a screenshot before sending device input.", 400)
	}
	action := &Action{FrameID: frame.FrameID, Viewport: &frame.Viewport}
	switch s.Type {
	case "click", "double_click":
		point, err := s.PixelPoint.normalized(frame.Viewport)
		if err != nil {
			return nil, err
		}
		action.Type, action.Point = "tap", point
		if s.Type == "double_click" {
			action.Type = "double_tap"
		}
	case "drag":
		if len(s.Path) < 2 || len(s.Path) > 100 {
			return nil, invalid
		}
		points := make([]Point, 0, len(s.Path))
		for _, point := range s.Path {
			p, err := point.normalized(frame.Viewport)
			if err != nil {
				return nil, err
			}
			points = append(points, *p)
		}
		action.Type, action.Point, action.End = "drag", &points[0], &points[len(points)-1]
		action.Waypoints = points[1 : len(points)-1]
	case "scroll":
		point, err := s.PixelPoint.normalized(frame.Viewport)
		if err != nil {
			return nil, err
		}
		if s.ScrollX == nil || s.ScrollY == nil || *s.ScrollX < -10000 || *s.ScrollX > 10000 || *s.ScrollY < -10000 || *s.ScrollY > 10000 ||
			*s.ScrollX == 0 && *s.ScrollY == 0 {
			return nil, invalid
		}
		x := min(frame.Width-1, max(0, *s.X-*s.ScrollX))
		y := min(frame.Height-1, max(0, *s.Y-*s.ScrollY))
		if x == *s.X && y == *s.Y {
			return nil, Error("INVALID_COORDINATE", "The scroll gesture cannot start at that edge. Choose a point toward the center of the scrollable area.", 400)
		}
		end, err := (PixelPoint{X: &x, Y: &y}).normalized(frame.Viewport)
		if err != nil {
			return nil, err
		}
		action.Type, action.Point, action.End = "scroll", point, end
	case "keypress":
		if len(s.Keys) != 1 {
			return nil, invalid
		}
		key := strings.ToLower(s.Keys[0])
		key = strings.TrimPrefix(key, "arrow")
		switch key {
		case "return":
			key = "enter"
		case "esc":
			key = "escape"
		case "up", "down", "left", "right":
			key = "dpad_" + key
		}
		if !slices.Contains(navigationKeys, key) {
			return nil, unsupported
		}
		action.Type, action.Key = "key", key
	case "type":
		action.Type, action.Text = "type", s.Text
	default:
		return nil, invalid
	}
	return action, nil
}

var navigationKeys = []string{
	"home", "back", "overview", "enter", "backspace", "tab", "escape", "menu",
	"dpad_up", "dpad_down", "dpad_left", "dpad_right", "volume_up", "volume_down", "volume_mute",
	"notification_shade", "quick_settings",
}
