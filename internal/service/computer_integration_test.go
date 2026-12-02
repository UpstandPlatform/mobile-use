package service_test

import (
	"context"
	"encoding/json"
	"errors"
	"reflect"
	"slices"
	"testing"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
	"mobile-use/internal/agent"
	"mobile-use/internal/wire"
)

func TestComputerUseEndToEnd(t *testing.T) {
	f := setup(t)
	ctx := t.Context()
	caps := []wire.Capability{wire.Screen, wire.Touch, wire.Tree}
	enroll(t, f, f.device, wire.Personal, caps)
	session := request[wire.Session](t, f.agent, "POST", "/v1/sessions", wire.StartSession{
		DeviceID: f.device, Purpose: "Verify the screenshot action loop", Capabilities: caps,
	})
	run := func(op wire.Operation, want error) wire.Result {
		t.Helper()
		result, err := f.agent.Operation(ctx, session.ID, op)
		var fault *wire.Fault
		if want == nil && err != nil || want != nil && (!errors.As(err, &fault) || fault.Code != wire.Public(want).Code) {
			t.Fatalf("operation %s: got %v, want %v", op.ID, err, want)
		}
		return result
	}
	shot := wire.Operation{ID: "initial", Kind: "computer", Computer: &wire.ComputerRequest{Actions: []wire.ComputerAction{}}}
	run(shot, wire.ErrExpired)
	base := "/v1/sessions/" + session.ID
	request[wire.Session](t, f.owner, "POST", base+"/approve", nil)

	clientTransport, serverTransport := mcp.NewInMemoryTransports()
	server, err := agent.New(agent.Remote{Client: f.agent}).Connect(ctx, serverTransport, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	conn, err := mcp.NewClient(&mcp.Implementation{Name: "mobile-use-test"}, nil).Connect(ctx, clientTransport, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	mcpResult, err := conn.CallTool(ctx, &mcp.CallToolParams{Name: "computer_use", Arguments: map[string]any{
		"session_id": session.ID, "operation_id": "mcp-shot", "actions": []any{}, "tree": true,
	}})
	if err != nil || mcpResult.IsError || len(mcpResult.Content) != 2 {
		t.Fatalf("MCP screenshot: %+v, %v", mcpResult, err)
	}
	var observed wire.Result
	if err := json.Unmarshal([]byte(mcpResult.Content[0].(*mcp.TextContent).Text), &observed); err != nil {
		t.Fatal(err)
	}
	if image, ok := mcpResult.Content[1].(*mcp.ImageContent); !ok || image.MIMEType != "image/png" ||
		observed.Observation == nil || observed.Observation.Image != nil || len(observed.Observation.Nodes) != 1 {
		t.Fatalf("MCP result did not carry separate image and metadata: %+v", observed)
	}
	toFrame := func(obs *wire.Observation) *wire.ComputerFrame {
		return &wire.ComputerFrame{FrameID: obs.FrameID, Viewport: wire.Viewport{Width: obs.Width, Height: obs.Height}}
	}
	x, y, dx, dy := 19, 85, 0, 30
	point := wire.PixelPoint{X: &x, Y: &y}
	batch := wire.Operation{ID: "ordered-batch", Kind: "computer", Computer: &wire.ComputerRequest{
		Frame: toFrame(observed.Observation),
		Actions: []wire.ComputerAction{
			{Type: "click", PixelPoint: point, Button: "left"},
			{Type: "scroll", PixelPoint: point, ScrollX: &dx, ScrollY: &dy},
		},
	}}
	recorded := make(chan wire.Action, 2)
	record := func(_ context.Context, action wire.Action) error {
		recorded <- action
		return nil
	}
	f.driver.onAction.Store(&record)
	result := run(batch, nil)
	if result.State != wire.Succeeded || result.Computer.Completed != 2 || result.Observation.Image == nil ||
		result.Observation.FrameID == observed.Observation.FrameID || len(recorded) != 2 {
		t.Fatalf("batch result %+v, dispatched %d", result, len(recorded))
	}
	first, second := <-recorded, <-recorded
	if first.Type != "tap" || first.FrameID == second.FrameID || second.Type != "scroll" || second.End.Y >= second.Point.Y {
		t.Fatalf("unexpected ordered translation: %+v %+v", first, second)
	}
	f.driver.onAction.Store(nil)
	replay := run(batch, nil)
	if replay.State != wire.Succeeded || replay.Observation != nil || f.driver.actions.Load() != 2 {
		t.Fatalf("replayed batch was dispatched or cached its image: %+v", replay)
	}

	invalid := batch
	invalid.ID = "invalid"
	invalid.Computer = &wire.ComputerRequest{Frame: toFrame(result.Observation), Actions: append(slices.Clone(batch.Computer.Actions), wire.ComputerAction{Type: "move", PixelPoint: point})}
	run(invalid, wire.Error("UNSUPPORTED_COMPUTER_ACTION", "", 422))
	invalid.Computer.Actions[2] = wire.ComputerAction{Type: "type", Text: "no text grant"}
	run(invalid, wire.ErrForbidden)
	if f.driver.actions.Load() != 2 {
		t.Fatal("invalid or unapproved batch dispatched input")
	}

	batch.ID = "stale"
	stale := run(batch, nil)
	if !reflect.DeepEqual(stale.Computer, &wire.ComputerProgress{FailedIndex: new(0)}) || stale.Fault.Code != wire.ErrStale.Code {
		t.Fatalf("stale result: %+v", stale)
	}

	batch.ID = "partial"
	batch.Computer.Frame = toFrame(result.Observation)
	batch.Computer.Actions = append(batch.Computer.Actions, wire.ComputerAction{Type: "double_click", PixelPoint: point})
	failScroll := func(_ context.Context, action wire.Action) error {
		if action.Type == "scroll" {
			return wire.ErrUnknown
		}
		return nil
	}
	f.driver.onAction.Store(&failScroll)
	partial := run(batch, nil)
	if partial.State != wire.Unknown || partial.Computer.Completed != 1 || *partial.Computer.FailedIndex != 1 ||
		partial.Observation != nil || f.driver.actions.Load() != 4 {
		t.Fatalf("partial batch continued after uncertain input: %+v", partial)
	}
	request[wire.Session](t, f.owner, "POST", base+"/end", nil)
	shot.ID = "revoked"
	run(shot, wire.ErrExpired)
}

func TestComputerUseStopsAfterOwnerPausesAndBlocksOverlappingInput(t *testing.T) {
	f := setup(t)
	ctx := t.Context()
	caps := []wire.Capability{wire.Screen, wire.Touch}
	enroll(t, f, f.device, wire.Personal, caps)
	session := request[wire.Session](t, f.agent, "POST", "/v1/sessions", wire.StartSession{DeviceID: f.device, Purpose: "Verify exclusive batch", Capabilities: caps})
	base := "/v1/sessions/" + session.ID
	request[wire.Session](t, f.owner, "POST", base+"/approve", nil)
	initial, err := f.agent.Operation(ctx, session.ID, wire.Operation{Kind: "computer", Computer: &wire.ComputerRequest{Actions: []wire.ComputerAction{}}})
	if err != nil || initial.Observation == nil {
		t.Fatalf("screenshot: %+v, %v", initial, err)
	}
	started := make(chan struct{})
	block := func(ctx context.Context, _ wire.Action) error {
		close(started)
		<-ctx.Done()
		return wire.ErrUnknown
	}
	f.driver.onAction.Store(&block)
	shot := initial.Observation
	tap := wire.ComputerAction{Type: "click", PixelPoint: wire.PixelPoint{X: new(10), Y: new(20)}}
	batch := wire.Operation{ID: "in-flight", Kind: "computer", Computer: &wire.ComputerRequest{
		Frame:   &wire.ComputerFrame{FrameID: shot.FrameID, Viewport: wire.Viewport{Width: shot.Width, Height: shot.Height}},
		Actions: []wire.ComputerAction{tap, tap},
	}}
	done := make(chan wire.Result, 1)
	go func() {
		result, err := f.agent.Operation(ctx, session.ID, batch)
		if err != nil {
			t.Error(err)
		}
		done <- result
	}()
	select {
	case <-started:
	case <-done:
		t.Fatal("batch exited before dispatch")
	case <-time.After(5 * time.Second):
		t.Fatal("batch did not dispatch input")
	}
	duplicate, err := f.agent.Operation(ctx, session.ID, batch)
	if err != nil || duplicate.State != wire.Executing {
		t.Fatalf("in-flight attempt: %+v %v", duplicate, err)
	}
	_, err = f.agent.Operation(ctx, session.ID, wire.Operation{Kind: "observe", Observe: &wire.ObserveRequest{Screen: true}})
	if err == nil || wire.Public(err).Code != "OPERATION_IN_PROGRESS" {
		t.Fatalf("overlap: %v", err)
	}
	request[wire.Session](t, f.owner, "POST", base+"/pause", nil)
	interrupted := <-done
	if interrupted.State != wire.Unknown || f.driver.actions.Load() != 1 {
		t.Fatalf("pause did not stop the batch: %+v", interrupted)
	}
}
