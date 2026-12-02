package service

import (
	"context"
	"errors"
	"time"

	"mobile-use/internal/connector"
	"mobile-use/internal/store"
	"mobile-use/internal/wire"
)

func (s *Service) computer(ctx context.Context, ticket store.Ticket) wire.Result {
	batch := ticket.Dispatch.Operation.Computer
	progress := &wire.ComputerProgress{}
	result := wire.Result{ID: ticket.Dispatch.Operation.ID, State: wire.Failed, Computer: progress}
	frame := batch.Frame

	dispatch := func(op wire.Operation) (wire.Result, error) {
		if ctx.Err() != nil {
			return wire.Result{}, wire.ErrExpired
		}
		now := time.Now()
		leaseDeadline, err := s.Store.ConfirmedDeadline(ctx, ticket.Target, now)
		if err != nil {
			return wire.Result{}, err
		}
		cmd := ticket.Dispatch
		cmd.Deadline = minTime(cmd.Deadline, minTime(leaseDeadline, now.Add(store.ConnectorTTL)))
		cmd.Operation = op
		step, cancel := context.WithDeadline(ctx, cmd.Deadline)
		defer cancel()
		reply, err := s.Hub.Dispatch(step, ticket.Target, cmd)
		if err != nil {
			if op.Kind == "act" && step.Err() != nil {
				return wire.Result{}, wire.ErrUnknown
			}
			return wire.Result{}, err
		}
		if reply.ID != op.ID || reply.State != wire.Succeeded && reply.State != wire.Failed && reply.State != wire.Unknown {
			return wire.Result{}, wire.ErrUnknown
		}
		return reply, nil
	}
	capture := func(tree, fresh bool) (*wire.Observation, error) {
		var reply wire.Result
		for attempt := 0; ; attempt++ {
			var err error
			reply, err = dispatch(wire.Operation{ID: wire.NewID(), Kind: "observe",
				Observe: &wire.ObserveRequest{Screen: true, Tree: tree, Fresh: fresh}})
			if err == nil && reply.Fault != nil {
				err = reply.Fault
			}
			if err == nil {
				break
			}
			code := wire.Public(err).Code
			if attempt == 3 || code != "DEVICE_TRANSITION" && code != wire.ErrStale.Code {
				return nil, err
			}
			if err := waitComputer(ctx, 180*time.Millisecond); err != nil {
				return nil, err
			}
		}
		obs := reply.Observation
		if reply.State != wire.Succeeded || obs == nil || obs.Image == nil {
			return nil, wire.Error("SCREENSHOT_UNAVAILABLE", "The phone did not return a screenshot. Check screen sharing and observe again.", 409)
		}
		width, height, err := connector.ImageDimensions(obs.Image.Data)
		if err != nil {
			return nil, wire.Error("SCREENSHOT_UNAVAILABLE", "The phone returned an unreadable screenshot.", 409)
		}
		return computerImageCoordinates(obs, width, height), nil
	}
	fail := func(err error) wire.Result {
		result.Fault = wire.Public(err)
		return result
	}

	changed := false
	for index, step := range batch.Actions {
		progress.FailedIndex = &index
		action, err := step.Action(batch.Frame)
		if err != nil {
			return fail(err)
		}
		switch step.Type {
		case "wait":
			if err := waitComputer(ctx, time.Second); err != nil {
				return fail(err)
			}
		case "screenshot":
			// The final screenshot is captured after all steps. An intermediate
			// screenshot can supply the next fresh reference after input.
			if index != len(batch.Actions)-1 {
				observation, err := capture(false, changed && frame == nil)
				if err != nil {
					return fail(err)
				}
				if changed && frame == nil {
					frame = &wire.ComputerFrame{FrameID: observation.FrameID,
						Viewport: wire.Viewport{Width: observation.Width, Height: observation.Height}}
				}
			}
		default:
			if frame == nil {
				observation, err := capture(false, true)
				if err != nil {
					return fail(err)
				}
				frame = &wire.ComputerFrame{FrameID: observation.FrameID,
					Viewport: wire.Viewport{Width: observation.Width, Height: observation.Height}}
			}
			if frame.Viewport != batch.Frame.Viewport {
				return fail(wire.ErrStale)
			}
			action.FrameID = frame.FrameID
			reply, err := dispatch(wire.Operation{ID: wire.NewID(), Kind: "act", Action: action})
			if err == nil && reply.Fault != nil {
				err = reply.Fault
			}
			if err != nil || reply.State != wire.Succeeded {
				if errors.Is(err, wire.ErrUnknown) || reply.State == wire.Unknown || reply.State == wire.Executing || err == nil {
					result.State = wire.Unknown
					return fail(wire.ErrUnknown)
				}
				return fail(err)
			}
			s.publishConnectorGesture(ctx, ticket.Target, *action)
			frame, changed = nil, true
		}
		progress.Completed++
	}
	progress.FailedIndex = nil
	observation, err := capture(batch.Tree, changed)
	if err != nil {
		return fail(err)
	}
	result.State, result.Observation = wire.Succeeded, observation
	return result
}

func (s *Service) publishConnectorGesture(ctx context.Context, target store.Target, action wire.Action) {
	if target.Connector == phoneConnector(target.Device) {
		return
	}
	if publisher, ok := s.Hub.Companion.(interface {
		PublishGesture(context.Context, store.Target, wire.Action)
	}); ok {
		publisher.PublishGesture(ctx, target, action)
	}
}

func waitComputer(ctx context.Context, duration time.Duration) error {
	timer := time.NewTimer(duration)
	defer timer.Stop()
	select {
	case <-timer.C:
		return nil
	case <-ctx.Done():
		return wire.ErrExpired
	}
}

func minTime(a, b time.Time) time.Time {
	if a.Before(b) {
		return a
	}
	return b
}

func computerImageCoordinates(observation *wire.Observation, width, height int) *wire.Observation {
	obs := *observation
	obs.Nodes = append([]wire.Node(nil), obs.Nodes...)
	if obs.Width > 0 && obs.Height > 0 {
		for index := range obs.Nodes {
			bounds := &obs.Nodes[index].Bounds
			bounds.X = bounds.X * width / obs.Width
			bounds.Y = bounds.Y * height / obs.Height
			bounds.Width = bounds.Width * width / obs.Width
			bounds.Height = bounds.Height * height / obs.Height
		}
	}
	obs.Width, obs.Height = width, height
	return &obs
}
