//go:build windows

package main

import (
	"golang.org/x/sys/windows"
	"os"
)

func bootstrapOutputConsole(out *os.File) error {
	// GetConsoleMode rejects NUL/ordinary character devices. Screen-buffer lookup
	// additionally requires an output console rather than a console input handle.
	var mode uint32
	handle := windows.Handle(out.Fd())
	if err := windows.GetConsoleMode(handle, &mode); err != nil {
		return err
	}
	var info windows.ConsoleScreenBufferInfo
	return windows.GetConsoleScreenBufferInfo(handle, &info)
}
