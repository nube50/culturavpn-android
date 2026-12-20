package vkturn

import (
	"context"
	"log"
	"net"
	"sync"
	"sync/atomic"
	"time"
)

var pktPool = sync.Pool{
	New: func() interface{} {
		return make([]byte, 2048)
	},
}

func getPktBuf(size int) []byte {
	b := pktPool.Get().([]byte)
	if cap(b) < size {
		b = make([]byte, size)
	}
	return b[:size]
}

func putPktBuf(b []byte) {
	if cap(b) < 2048 {
		return
	}
	pktPool.Put(b[:cap(b)])
}

const (
	returnChBuf = 384

	// chunkSize is the number of consecutive packets sent to one worker
	// before switching to the next.
	//
	// Why: with round-robin (chunk=1) each packet goes through a different TURN relay
	// with different latency, causing reorder on the server. TCP inside WireGuard
	// treats reorder as loss -> cwnd collapse -> single-flow throughput
	// drops to ~8 KB/s.
	//
	// With chunk=8: packets within one TCP congestion window (~10 packets at
	// initial cwnd) go through one TURN relay -> arrive in order.
	// Reorder is only possible across chunk boundaries, covered by the WG replay
	// window (2048 packets).
	//
	// Aggregate throughput is unchanged - all workers are still loaded
	// evenly (each gets 1/N of the total traffic over time).
	chunkSize = 8
)

type WorkerSlot struct {
	ID     int
	SendCh chan []byte
}

type Dispatcher struct {
	localConn  net.PacketConn
	clientAddr atomic.Pointer[net.Addr]
	workers    atomic.Pointer[[]*WorkerSlot]
	mu         sync.Mutex // used for writes only
	rrIndex    int
	rrCount    int
	ReturnCh   chan []byte
	ctx        context.Context
	cancel     context.CancelFunc
	wg         sync.WaitGroup
	stats      *Stats
}

func NewDispatcher(ctx context.Context, localConn net.PacketConn, stats *Stats) *Dispatcher {
	dctx, dcancel := context.WithCancel(ctx)
	d := &Dispatcher{
		localConn: localConn,
		ReturnCh:  make(chan []byte, returnChBuf),
		ctx:       dctx,
		cancel:    dcancel,
		stats:     stats,
	}

	empty := make([]*WorkerSlot, 0)
	d.workers.Store(&empty)

	d.wg.Add(2)
	go d.readLoop()
	go d.writeLoop()
	return d
}

func (d *Dispatcher) Shutdown() {
	d.cancel()
	// Wake readLoop without closing the socket: the local UDP socket is the
	// tunnel's STABLE endpoint and outlives the dispatcher (it is reused across
	// relay re-bootstraps so LocalEndpoint() never moves). A read deadline in the
	// past unblocks the in-flight ReadFrom; we clear it so the next session's
	// dispatcher reads normally.
	_ = d.localConn.SetReadDeadline(time.Now())
	d.wg.Wait()
	_ = d.localConn.SetReadDeadline(time.Time{})
}

func (d *Dispatcher) Register(w *WorkerSlot) {
	d.mu.Lock()
	defer d.mu.Unlock()
	oldWorkers := d.workers.Load()
	newWorkers := make([]*WorkerSlot, len(*oldWorkers)+1)
	copy(newWorkers, *oldWorkers)
	newWorkers[len(*oldWorkers)] = w
	d.workers.Store(&newWorkers)
	log.Printf("[disp] worker #%d registered (total: %d)", w.ID, len(newWorkers))
}

func (d *Dispatcher) Unregister(slot *WorkerSlot) {
	d.mu.Lock()
	defer d.mu.Unlock()
	oldWorkers := d.workers.Load()
	newWorkers := make([]*WorkerSlot, 0, len(*oldWorkers))
	for _, w := range *oldWorkers {
		if w != slot {
			newWorkers = append(newWorkers, w)
		}
	}
	d.workers.Store(&newWorkers)
	log.Printf("[disp] worker #%d unregistered (remaining: %d)", slot.ID, len(newWorkers))
}

// readLoop reads WireGuard packets and distributes them to workers in chunks.
//
// Logic: send chunkSize consecutive packets to one worker, then move
// to the next. If the current worker is overloaded (channel full) - immediately
// find a free worker and start a new chunk on it. This guarantees:
//   - within a chunk packets go through one TURN relay -> in-order delivery
//   - between chunks - different relays -> maximum aggregate throughput
//   - no blocking, no buffering, no extra latency
func (d *Dispatcher) readLoop() {
	defer d.wg.Done()

	for {
		if err := d.ctx.Err(); err != nil {
			return
		}

		pkt := getPktBuf(2048)

		n, addr, err := d.localConn.ReadFrom(pkt)
		if err != nil {
			putPktBuf(pkt)
			if d.ctx.Err() != nil {
				return
			}
			time.Sleep(10 * time.Millisecond)
			continue
		}
		pkt = pkt[:n]

		d.clientAddr.Store(&addr)
		atomic.AddInt64(&d.stats.TotalBytesUp, int64(n))

		workersPtr := d.workers.Load()
		if workersPtr == nil || len(*workersPtr) == 0 {
			putPktBuf(pkt)
			continue
		}

		ws := *workersPtr
		nw := len(ws)

		sent := false
		idx := d.rrIndex % nw

		// Try the current worker (chunk affinity)
		w := ws[idx]
		select {
		case w.SendCh <- pkt:
			sent = true
			d.rrCount++
			if d.rrCount >= chunkSize {
				d.rrIndex = (idx + 1) % nw
				d.rrCount = 0
			}
		default:
			// Current worker overloaded - find a free one, start a new chunk
			for i := 1; i < nw; i++ {
				altIdx := (idx + i) % nw
				select {
				case ws[altIdx].SendCh <- pkt:
					sent = true
					d.rrIndex = altIdx
					d.rrCount = 1 // first packet of the new chunk already sent
				default:
				}
				if sent {
					break
				}
			}
		}

		if !sent {
			// All workers overloaded - advance the pointer, drop the packet
			d.rrIndex = (idx + 1) % nw
			d.rrCount = 0
			putPktBuf(pkt)
		}
	}
}

func (d *Dispatcher) writeLoop() {
	defer d.wg.Done()

	for {
		select {
		case <-d.ctx.Done():
			return
		case pkt := <-d.ReturnCh:
			addrPtr := d.clientAddr.Load()
			if addrPtr == nil {
				putPktBuf(pkt)
				continue
			}
			addr := *addrPtr
			if _, err := d.localConn.WriteTo(pkt, addr); err != nil {
				if d.ctx.Err() != nil {
					putPktBuf(pkt)
					return
				}
			}
			atomic.AddInt64(&d.stats.TotalBytesDown, int64(len(pkt)))
			putPktBuf(pkt)
		}
	}
}
