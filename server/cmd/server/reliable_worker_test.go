package main

import (
	"context"
	"errors"
	"io"
	"log"
	"sync/atomic"
	"testing"
	"time"
)

// W11 独立审计 F1 修复锚定：runReliableWorker 必须穿过记录级失败继续 tick，
// 只对批级 fatal fail-stop。step 为注入函数，worker 本体零 Hub 依赖。

func TestReliableWorkerContinuesThroughRecordFailures(t *testing.T) {
	var calls int32
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		runReliableWorker(ctx, log.New(io.Discard, "", 0), func(context.Context) (error, error) {
			atomic.AddInt32(&calls, 1)
			return errors.New("record backoff (absorbed)"), nil // 记录级：绝不停机
		})
	}()
	time.Sleep(2500 * time.Millisecond) // ≥2 个 tick（1s 周期）
	cancel()
	<-done
	if got := atomic.LoadInt32(&calls); got < 2 {
		t.Fatalf("记录级失败后 worker 应继续 tick，实际调用 %d 次", got)
	}
}

func TestReliableWorkerStopsOnlyOnFatal(t *testing.T) {
	var calls int32
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan struct{})
	go func() {
		defer close(done)
		runReliableWorker(ctx, log.New(io.Discard, "", 0), func(context.Context) (error, error) {
			n := atomic.AddInt32(&calls, 1)
			if n == 1 {
				return errors.New("record backoff (absorbed)"), nil
			}
			return nil, errors.New("reopen required") // 批级：停机
		})
	}()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("fatal 后 worker 未停机")
	}
	if got := atomic.LoadInt32(&calls); got != 2 {
		t.Fatalf("应先穿过一次记录级失败再停机，实际调用 %d 次", got)
	}
}

func TestReliableWorkerExitsOnContextCancel(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		runReliableWorker(ctx, log.New(io.Discard, "", 0), func(context.Context) (error, error) { return nil, nil })
	}()
	cancel()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("ctx 取消后 worker 未退出")
	}
}
