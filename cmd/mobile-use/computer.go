package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"

	"mobile-use/internal/agent"
	"mobile-use/internal/wire"
)

const computerUsage = `usage:
  mobile-use computer start DEVICE_ID PURPOSE CAPABILITY [CAPABILITY ...]
  mobile-use computer status SESSION_ID
  mobile-use computer run [--image FILE] [--operation-id ID] SESSION_ID [JSON_FILE|-]
  mobile-use computer end SESSION_ID

Run with no JSON file for a screenshot. Input JSON contains actions, an optional
tree flag, and the last screenshot's frame_id, width and height under frame.
Use --image to write the screenshot to a new file and omit base64 from stdout.`

func cmdComputer(ctx context.Context, args []string) error {
	if len(args) == 0 || args[0] == "--help" || args[0] == "-h" {
		fmt.Println(computerUsage)
		return nil
	}
	api, err := newClient(false)
	if err != nil {
		return err
	}
	backend := agent.Remote{Client: api}
	switch args[0] {
	case "start":
		if len(args) < 4 {
			return errors.New(computerUsage)
		}
		caps := make([]wire.Capability, 0, len(args)-3)
		for _, raw := range args[3:] {
			caps = append(caps, wire.Capability(raw))
		}
		session, err := backend.Start(ctx, wire.StartSession{DeviceID: args[1], Purpose: args[2], Capabilities: caps})
		if err != nil {
			return err
		}
		return json.NewEncoder(os.Stdout).Encode(session)
	case "status", "end":
		if len(args) != 2 {
			return errors.New(computerUsage)
		}
		request := backend.Session
		if args[0] == "end" {
			request = backend.End
		}
		session, err := request(ctx, args[1])
		if err != nil {
			return err
		}
		return json.NewEncoder(os.Stdout).Encode(session)
	case "run":
		return runComputer(ctx, backend, args[1:])
	default:
		return errors.New(computerUsage)
	}
}

func runComputer(ctx context.Context, backend agent.Backend, args []string) error {
	flags := flag.NewFlagSet("computer run", flag.ContinueOnError)
	imagePath := flags.String("image", "", "Write screenshot to a new file")
	operationID := flags.String("operation-id", "", "ID to use for this batch and exact status retries")
	if err := flags.Parse(args); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return nil
		}
		return err
	}
	if flags.NArg() < 1 || flags.NArg() > 2 {
		return errors.New(computerUsage)
	}
	request := wire.ComputerRequest{Actions: []wire.ComputerAction{}}
	if flags.NArg() == 2 {
		var input io.Reader = os.Stdin
		if path := flags.Arg(1); path != "-" {
			file, err := os.Open(path)
			if err != nil {
				return err
			}
			defer file.Close()
			input = file
		}
		const maxSize = 128 << 10
		data, err := io.ReadAll(io.LimitReader(input, maxSize+1))
		if err != nil {
			return err
		}
		if len(data) > maxSize {
			return errors.New("computer request exceeds 128 KiB")
		}
		decoder := json.NewDecoder(bytes.NewReader(data))
		decoder.DisallowUnknownFields()
		request = wire.ComputerRequest{}
		if err := decoder.Decode(&request); err != nil {
			return err
		}
		if decoder.Decode(new(any)) != io.EOF {
			return errors.New("expected one computer request")
		}
	}
	id := *operationID
	if id == "" {
		id = wire.NewID()
	}
	op := wire.Operation{ID: id, Kind: "computer", Computer: &request}
	if _, err := op.Required(); err != nil {
		return err
	}
	result, err := backend.Operation(ctx, flags.Arg(0), op)
	if err != nil {
		return fmt.Errorf("computer operation %s: %w", id, err)
	}
	var imageErr error
	if *imagePath != "" && result.Observation != nil && result.Observation.Image != nil {
		imageErr = writeNew(*imagePath, result.Observation.Image.Data, 0600)
		result.Observation.Image = nil
	}
	if err := json.NewEncoder(os.Stdout).Encode(result); err != nil {
		return err
	}
	if imageErr != nil {
		return fmt.Errorf("operation %s completed with screenshot output error: %w", id, imageErr)
	}
	if result.State != wire.Succeeded {
		if result.Fault != nil {
			return result.Fault
		}
		return fmt.Errorf("computer operation %s is %s", id, result.State)
	}
	return nil
}
