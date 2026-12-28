package main

import (
	"bytes"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"math/rand"
	"net"
	"net/http"
	"os"
	"os/signal"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/gorilla/websocket"
)

var (
	mode            = flag.String("mode", "conn", "conn|private|group|login|pull|drain|mixed")
	httpBase        = flag.String("http", "http://172.27.0.12:8080", "platform base url")
	wsList          = flag.String("ws", "ws://172.27.0.12:8878/im,ws://172.27.0.12:8888/im", "comma separated ws urls")
	secret          = flag.String("secret", "MIIBIjANBgkq", "jwt access token secret")
	from            = flag.Int64("from", 1, "first user id")
	to              = flag.Int64("to", 100, "last user id")
	connRate        = flag.Int("rate", 2000, "ws connects per second")
	hold            = flag.Duration("hold", 60*time.Second, "conn/mixed mode: hold time after all connected")
	hbInterval      = flag.Duration("hb", 20*time.Second, "heartbeat interval")
	friends         = flag.Int("friends", 50, "private: friends per user (ring, must match seed)")
	ringSize        = flag.Int64("ring", 1000, "private: users in friend ring (must match seed)")
	rounds          = flag.Int("rounds", 10, "messages per friend (private) / per sender (group) when -duration=0")
	warmupDur       = flag.Duration("warmup", 0, "warmup duration before steady measurement")
	steadyDur       = flag.Duration("duration", 0, "steady-state measurement duration (0 = use -rounds)")
	msgSize         = flag.Int("msgsize", 128, "exact message content byte length")
	onlineRatio     = flag.Float64("online-ratio", 1.0, "group: fraction of members online (0..1]")
	maxGroups       = flag.Int("max-groups", 0, "group: max number of groups of size -gsize to use (0 = all)")
	qps             = flag.Float64("qps", 0, "global send rate limit (0 = unlimited)")
	burstEvery      = flag.Duration("burst-every", 0, "group: if >0, send bursts periodically (sleep half, burst half)")
	conc            = flag.Int("c", 100, "login/pull concurrency")
	dur             = flag.Duration("d", 30*time.Second, "login/pull/drain duration")
	groupFile       = flag.String("groups", "/opt/boxbench/groups.json", "group: group definition file")
	groupSize       = flag.Int("gsize", 100, "group: pick groups of this size")
	senders         = flag.Int("senders", 10, "group: senders per group")
	drainWait       = flag.Duration("drain", 20*time.Second, "max idle wait for pending deliveries")
	ackEnabled      = flag.Bool("ack", true, "send delivery ack for private messages")
	privateTrace    = flag.String("private-trace", "", "mixed: write private send and receive events as JSONL")
	settle          = flag.Duration("settle", 0, "mixed: keep receiving and acknowledging after sending stops")
	outFile         = flag.String("out", "/opt/boxbench/results/results.jsonl", "append json summary here")
	label           = flag.String("label", "", "label for result")
	password        = flag.String("pwd", "123456", "login password")
	bindPorts       = flag.Bool("bindports", false, "explicit source ports per ws url for >50k conns")
	activeRatio     = flag.Float64("active-ratio", 0.05, "mixed: active sender ratio")
	churnRate       = flag.Float64("churn-rate", 0, "mixed: reconnect churn per second")
	drainMatch      = flag.String("drain-match", ":887", "drain: substring matching draining/killed server ws url")
	probeAfterDrain = flag.Bool("probe-after-drain", true, "drain: verify post-migration message delivery for every migrated client")
	syncRecover     = flag.Bool("sync-recover", false, "drain: call /message/private/sync after drop to measure recovery")
)

// ---------- two-tier histogram (0..10s @ 100us, 10s..300s @ 1ms, explicit overflow bucket) ----------
const (
	fineStepUs    = 100              // 0.1ms resolution up to 10s
	fineMaxUs     = 10_000_000       // 10s
	fineBuckets   = fineMaxUs / fineStepUs // 100,000 buckets
	coarseStepUs  = 1_000            // 1ms resolution from 10s..300s
	coarseMaxUs   = 300_000_000      // 300s upper bound
	coarseBuckets = (coarseMaxUs - fineMaxUs) / coarseStepUs // 290,000 buckets
	totalBuckets  = fineBuckets + coarseBuckets
)

type Hist struct {
	b        []uint64
	overflow uint64
	count    uint64
	sum      uint64
	max      uint64
}

func NewHist() *Hist { return &Hist{b: make([]uint64, totalBuckets)} }

func (h *Hist) Add(d time.Duration) {
	us := uint64(d.Microseconds())
	if d < 0 {
		us = 0
	}
	if us < fineMaxUs {
		atomic.AddUint64(&h.b[us/fineStepUs], 1)
	} else if us < coarseMaxUs {
		idx := fineBuckets + (us-fineMaxUs)/coarseStepUs
		atomic.AddUint64(&h.b[idx], 1)
	} else {
		atomic.AddUint64(&h.overflow, 1)
	}
	atomic.AddUint64(&h.count, 1)
	atomic.AddUint64(&h.sum, us)
	for {
		m := atomic.LoadUint64(&h.max)
		if us <= m || atomic.CompareAndSwapUint64(&h.max, m, us) {
			break
		}
	}
}

func bucketUpperMs(idx int) float64 {
	if idx < fineBuckets {
		return float64(uint64(idx+1)*fineStepUs) / 1000.0
	}
	return float64(fineMaxUs+uint64(idx-fineBuckets+1)*coarseStepUs) / 1000.0
}

func (h *Hist) Snapshot() map[string]float64 {
	n := atomic.LoadUint64(&h.count)
	ovf := atomic.LoadUint64(&h.overflow)
	r := map[string]float64{
		"count":          float64(n),
		"overflow_count": float64(ovf),
		"upper_bound_ms": float64(coarseMaxUs) / 1000.0,
	}
	if n == 0 {
		return r
	}
	qs := []float64{0.5, 0.9, 0.95, 0.99, 0.999}
	names := []string{"p50", "p90", "p95", "p99", "p999"}
	var acc uint64
	qi := 0
	for i := range h.b {
		acc += atomic.LoadUint64(&h.b[i])
		for qi < len(qs) && float64(acc) >= qs[qi]*float64(n) {
			r[names[qi]+"_ms"] = bucketUpperMs(i)
			qi++
		}
		if qi == len(qs) {
			break
		}
	}
	maxMs := float64(atomic.LoadUint64(&h.max)) / 1000.0
	// Any quantile falling into overflow reports max_ms rather than silently capping at 60s
	for qi < len(qs) {
		r[names[qi]+"_ms"] = maxMs
		qi++
	}
	r["avg_ms"] = float64(atomic.LoadUint64(&h.sum)) / float64(n) / 1000.0
	r["max_ms"] = maxMs
	return r
}

// ---------- jwt ----------
func b64(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

func mintToken(uid int64) string {
	return mintTerminalToken(uid, 0)
}

func mintTerminalToken(uid int64, terminal int) string {
	info, _ := json.Marshal(map[string]any{
		"userId":   uid,
		"terminal": terminal,
		"userName": fmt.Sprintf("u%d", uid),
		"nickName": fmt.Sprintf("u%d", uid),
	})
	hdr := b64([]byte(`{"alg":"HS256","typ":"JWT"}`))
	pl, _ := json.Marshal(map[string]any{
		"aud":  strconv.FormatInt(uid, 10),
		"info": string(info),
		"exp":  time.Now().Add(24 * time.Hour).Unix(),
	})
	s := hdr + "." + b64(pl)
	m := hmac.New(sha256.New, []byte(*secret))
	m.Write([]byte(s))
	return s + "." + b64(m.Sum(nil))
}

// ---------- counters ----------
var (
	cConnOK, cConnFail, cConnClosed int64
	cReconnectSignals               int64
	cReconnectOK, cReconnectFail    int64
	cWarmupSendOK, cWarmupRecvGroup int64
	cWarmupRecvPrivate              int64
	cSendOK, cSendFail              int64
	cSendTimeout, cSendRateLimited  int64
	cRecvPrivate, cRecvGroup        int64
	cRecvDup, cRecvOutOfOrder       int64
	cSyncHintsRecv                  int64
	cAckSent                        int64
	cExpected                       int64
	cHbSent, cHbPong                int64
	connHist                        = NewHist()
	reconnectHist                   = NewHist()
	httpHist                        = NewHist()
	e2eHist                         = NewHist()
	errSample                       sync.Map
	upstreamDist                    sync.Map
	shuttingDown                    atomic.Bool
	trackDrainDetails               bool
	runStartNs                      int64
)

func noteErr(k string) {
	if len(k) > 160 {
		k = k[:160]
	}
	v, _ := errSample.LoadOrStore(k, new(int64))
	atomic.AddInt64(v.(*int64), 1)
}

func noteUpstream(u string) {
	if u == "" {
		return
	}
	v, _ := upstreamDist.LoadOrStore(u, new(int64))
	atomic.AddInt64(v.(*int64), 1)
}

// ---------- ws client ----------
type Client struct {
	uid             int64
	token           string
	conn            *websocket.Conn
	url             string
	initialURL      string
	allURLs         []string
	autoReconnect   bool
	reconnecting    atomic.Bool
	migrated        atomic.Bool
	migratedAt      atomic.Int64
	postMigrateRecv atomic.Int64
	probeReceived   atomic.Bool
	wmu             sync.Mutex
	amu             sync.Mutex
	acks            []int64
	rmu             sync.Mutex
	seenMsgIds      map[int64]struct{}
	lastSeqBySender map[int64]int64
}

var dialer = &websocket.Dialer{
	HandshakeTimeout: 15 * time.Second,
	ReadBufferSize:   2048,
	WriteBufferSize:  1024,
	NetDialContext:   (&net.Dialer{Timeout: 10 * time.Second}).DialContext,
}

const portLo, portHi = 10000, 60000

var (
	portMu   sync.Mutex
	nextPort = map[string]int{}
)

func boundDialer(url string) *websocket.Dialer {
	portMu.Lock()
	p := nextPort[url]
	nextPort[url] = (p + 1) % (portHi - portLo)
	portMu.Unlock()
	nd := &net.Dialer{
		Timeout:   10 * time.Second,
		LocalAddr: &net.TCPAddr{Port: portLo + p},
		Control: func(network, address string, c syscall.RawConn) error {
			var serr error
			err := c.Control(func(fd uintptr) {
				serr = syscall.SetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_REUSEADDR, 1)
			})
			if err != nil {
				return err
			}
			return serr
		},
	}
	return &websocket.Dialer{
		HandshakeTimeout: dialer.HandshakeTimeout,
		ReadBufferSize:   dialer.ReadBufferSize,
		WriteBufferSize:  dialer.WriteBufferSize,
		NetDialContext:   nd.DialContext,
	}
}

type inMsg struct {
	Cmd  int             `json:"cmd"`
	Data json.RawMessage `json:"data"`
}

type msgData struct {
	Id      json.Number `json:"id"`
	SeqNo   json.Number `json:"seqNo"`
	RecvId  json.Number `json:"recvId"`
	SendId  json.Number `json:"sendId"`
	Content string      `json:"content"`
}

type reconnectData struct {
	MaxDelayMs int64 `json:"maxDelayMs"`
}

func (c *Client) write(v []byte) error {
	c.wmu.Lock()
	defer c.wmu.Unlock()
	if c.conn == nil {
		return fmt.Errorf("ws not connected")
	}
	c.conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
	return c.conn.WriteMessage(websocket.TextMessage, v)
}

func dialAndLogin(uid int64, token, url string) (*websocket.Conn, error) {
	d := dialer
	if *bindPorts {
		d = boundDialer(url)
	}
	conn, _, err := d.Dial(url, nil)
	if err != nil {
		return nil, err
	}
	login, _ := json.Marshal(map[string]any{
		"cmd":  0,
		"data": map[string]any{"accessToken": token, "devId": fmt.Sprintf("bench-%d", uid)},
	})
	conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
	if err := conn.WriteMessage(websocket.TextMessage, login); err != nil {
		conn.Close()
		return nil, err
	}
	conn.SetReadDeadline(time.Now().Add(15 * time.Second))
	_, data, err := conn.ReadMessage()
	if err != nil {
		conn.Close()
		return nil, err
	}
	var m inMsg
	if json.Unmarshal(data, &m) != nil || m.Cmd != 0 {
		conn.Close()
		return nil, fmt.Errorf("unexpected login resp: %s", string(data))
	}
	conn.SetReadDeadline(time.Time{})
	return conn, nil
}

func connect(uid int64, url string) (*Client, error) {
	c := &Client{uid: uid, token: mintToken(uid), url: url, initialURL: url}
	if trackDrainDetails {
		c.seenMsgIds = make(map[int64]struct{}, 64)
		c.lastSeqBySender = make(map[int64]int64, 16)
	}
	st := time.Now()
	conn, err := dialAndLogin(uid, c.token, url)
	if err != nil {
		return nil, err
	}
	c.conn = conn
	connHist.Add(time.Since(st))
	go c.readLoop(conn)
	return c, nil
}

// Content format:
//   "w:<unixNano>|..." -> warmup message (excluded from steady metrics)
//   "m:<unixNano>|..." -> steady message
//   "p:<unixNano>|..." -> post-drain probe message
func parseContent(content string) (tag byte, ts int64, ok bool) {
	if len(content) < 3 || content[1] != ':' {
		return 0, 0, false
	}
	tag = content[0]
	s := content[2:]
	if i := strings.IndexByte(s, '|'); i >= 0 {
		s = s[:i]
	}
	v, err := strconv.ParseInt(s, 10, 64)
	return tag, v, err == nil
}

func (c *Client) handleReconnect(oldConn *websocket.Conn, maxDelayMs int64, fromSignal bool) {
	tSignal := time.Now()
	if maxDelayMs > 0 {
		time.Sleep(time.Duration(rand.Int63n(maxDelayMs)) * time.Millisecond)
	}
	if shuttingDown.Load() {
		c.reconnecting.Store(false)
		return
	}
	oldConn.Close()

	c.wmu.Lock()
	curURL := c.url
	urls := c.allURLs
	c.wmu.Unlock()

	candidates := make([]string, 0, len(urls))
	// Prefer endpoints that do NOT match the draining node first
	for _, u := range urls {
		if u != curURL && (*drainMatch == "" || !strings.Contains(u, *drainMatch)) {
			candidates = append(candidates, u)
		}
	}
	for _, u := range urls {
		if u != curURL && (*drainMatch != "" && strings.Contains(u, *drainMatch)) {
			candidates = append(candidates, u)
		}
	}
	if curURL != "" {
		candidates = append(candidates, curURL)
	}
	// Shuffle non-draining candidates to spread load across ports of surviving server
	healthyCount := 0
	for _, u := range candidates {
		if *drainMatch == "" || !strings.Contains(u, *drainMatch) {
			healthyCount++
		}
	}
	if healthyCount > 1 {
		rand.Shuffle(healthyCount, func(i, j int) { candidates[i], candidates[j] = candidates[j], candidates[i] })
	}

	var newConn *websocket.Conn
	var chosen string
	var lastErr error
	for attempt := 0; attempt < 25 && !shuttingDown.Load(); attempt++ {
		for _, target := range candidates {
			conn, err := dialAndLogin(c.uid, c.token, target)
			if err == nil {
				newConn = conn
				chosen = target
				break
			}
			lastErr = err
		}
		if newConn != nil {
			break
		}
		time.Sleep(200 * time.Millisecond)
	}
	if newConn == nil {
		c.reconnecting.Store(false)
		atomic.AddInt64(&cReconnectFail, 1)
		if lastErr != nil {
			noteErr("reconnect: " + lastErr.Error())
		}
		return
	}
	c.wmu.Lock()
	c.conn = newConn
	c.url = chosen
	c.wmu.Unlock()
	c.reconnecting.Store(false)
	c.migrated.Store(true)
	c.migratedAt.Store(time.Now().UnixNano())
	atomic.AddInt64(&cReconnectOK, 1)
	reconnectHist.Add(time.Since(tSignal))
	go c.readLoop(newConn)
}

func (c *Client) readLoop(conn *websocket.Conn) {
	for {
		_, data, err := conn.ReadMessage()
		if err != nil {
			if c.reconnecting.Load() {
				return
			}
			atomic.AddInt64(&cConnClosed, 1)
			if c.autoReconnect && !shuttingDown.Load() {
				if c.reconnecting.CompareAndSwap(false, true) {
					go c.handleReconnect(conn, 0, false)
				}
				return
			}
			if !shuttingDown.Load() {
				noteErr("ws read: " + err.Error())
			}
			return
		}
		var m inMsg
		if json.Unmarshal(data, &m) != nil {
			continue
		}
		switch m.Cmd {
		case 1:
			atomic.AddInt64(&cHbPong, 1)
		case 3, 4:
			var d msgData
			if json.Unmarshal(m.Data, &d) != nil {
				continue
			}
			if m.Cmd == 3 {
				if rid, _ := d.RecvId.Int64(); rid != c.uid {
					continue
				}
			}
			tag, ts, ok := parseContent(d.Content)
			if tag == 'p' {
				c.probeReceived.Store(true)
				continue
			}
			if tag == 'w' {
				if m.Cmd == 3 {
					atomic.AddInt64(&cWarmupRecvPrivate, 1)
				} else {
					atomic.AddInt64(&cWarmupRecvGroup, 1)
				}
				continue
			}
			// Ignore non-benchmark / historical redelivered messages whose content isn't tagged 'm:' or predates this run
			if tag != 'm' || (ok && runStartNs > 0 && ts < runStartNs) {
				continue
			}
			if ok {
				e2eHist.Add(time.Duration(time.Now().UnixNano() - ts))
			}
			if trackDrainDetails {
				mid, _ := d.Id.Int64()
				sid, _ := d.SendId.Int64()
				sq, _ := d.SeqNo.Int64()
				c.rmu.Lock()
				if mid > 0 {
					if _, dup := c.seenMsgIds[mid]; dup {
						atomic.AddInt64(&cRecvDup, 1)
					} else {
						c.seenMsgIds[mid] = struct{}{}
					}
				}
				if sq > 0 {
					if prev, exists := c.lastSeqBySender[sid]; exists && sq < prev {
						atomic.AddInt64(&cRecvOutOfOrder, 1)
					}
					if sq > c.lastSeqBySender[sid] {
						c.lastSeqBySender[sid] = sq
					}
				}
				c.rmu.Unlock()
				if c.migrated.Load() {
					c.postMigrateRecv.Add(1)
				}
			}
			if m.Cmd == 3 {
				recordPrivateEvent("received", d, "")
				atomic.AddInt64(&cRecvPrivate, 1)
				if *ackEnabled {
					if id, err := d.Id.Int64(); err == nil {
						c.amu.Lock()
						c.acks = append(c.acks, id)
						c.amu.Unlock()
					}
				}
			} else {
				atomic.AddInt64(&cRecvGroup, 1)
			}
		case 6:
			atomic.AddInt64(&cReconnectSignals, 1)
			if c.autoReconnect && !shuttingDown.Load() {
				var rd reconnectData
				_ = json.Unmarshal(m.Data, &rd)
				if rd.MaxDelayMs <= 0 {
					rd.MaxDelayMs = 3000
				}
				if c.reconnecting.CompareAndSwap(false, true) {
					go c.handleReconnect(conn, rd.MaxDelayMs, true)
				}
			}
		case 8:
			atomic.AddInt64(&cSyncHintsRecv, 1)
		case 2:
			noteErr("force logout")
		}
	}
}

func (c *Client) flushAcks() {
	c.amu.Lock()
	ids := c.acks
	c.acks = nil
	c.amu.Unlock()
	for len(ids) > 0 {
		n := len(ids)
		if n > 200 {
			n = 200
		}
		b, _ := json.Marshal(map[string]any{"cmd": 7, "data": map[string]any{"ids": ids[:n]}})
		if c.write(b) == nil {
			atomic.AddInt64(&cAckSent, int64(n))
		}
		ids = ids[n:]
	}
}

func connectList(uids []int64) map[int64]*Client {
	urls := strings.Split(*wsList, ",")
	clients := make(map[int64]*Client, len(uids))
	var mu sync.Mutex
	var wg sync.WaitGroup
	interval := time.Second / time.Duration(*connRate)
	start := time.Now()
	sem := make(chan struct{}, 2000)

	connecting := make(chan struct{})
	defer close(connecting)
	go func() {
		hb := []byte(`{"cmd":1,"data":{}}`)
		t := time.NewTicker(*hbInterval)
		defer t.Stop()
		for {
			select {
			case <-connecting:
				return
			case <-t.C:
			}
			mu.Lock()
			list := make([]*Client, 0, len(clients))
			for _, c := range clients {
				list = append(list, c)
			}
			mu.Unlock()
			st := time.Now()
			for _, c := range list {
				if c.write(hb) == nil {
					atomic.AddInt64(&cHbSent, 1)
				}
			}
			log.Printf("connect-phase heartbeat: %d clients in %v", len(list), time.Since(st))
		}
	}()

	for i, uid := range uids {
		next := start.Add(time.Duration(i) * interval)
		if d := time.Until(next); d > 0 {
			time.Sleep(d)
		}
		sem <- struct{}{}
		wg.Add(1)
		go func(uid int64, url string) {
			defer wg.Done()
			defer func() { <-sem }()
			var c *Client
			var err error
			for attempt := 0; attempt < 3; attempt++ {
				c, err = connect(uid, url)
				if err == nil {
					break
				}
				time.Sleep(time.Duration(300+rand.Intn(700)) * time.Millisecond)
			}
			if err != nil {
				atomic.AddInt64(&cConnFail, 1)
				noteErr("connect: " + err.Error())
				return
			}
			atomic.AddInt64(&cConnOK, 1)
			mu.Lock()
			clients[uid] = c
			mu.Unlock()
		}(uid, urls[i%len(urls)])
	}
	wg.Wait()
	log.Printf("connect done: ok=%d fail=%d in %.1fs (%.0f/s)", cConnOK, cConnFail, time.Since(start).Seconds(),
		float64(cConnOK)/time.Since(start).Seconds())
	return clients
}

func connectAll(fromId, toId int64) map[int64]*Client {
	uids := make([]int64, 0, toId-fromId+1)
	for u := fromId; u <= toId; u++ {
		uids = append(uids, u)
	}
	return connectList(uids)
}

func startHeartbeat(clients map[int64]*Client) {
	list := make([]*Client, 0, len(clients))
	for _, c := range clients {
		list = append(list, c)
	}
	go func() {
		hb := []byte(`{"cmd":1,"data":{}}`)
		n := len(list)
		if n == 0 {
			return
		}
		// Spread heartbeats smoothly across hbInterval using multiple workers for >=50k conns
		workers := 1
		if n >= 20000 {
			workers = 8
		} else if n >= 5000 {
			workers = 4
		}
		for w := 0; w < workers; w++ {
			lo := w * n / workers
			hi := (w + 1) * n / workers
			sub := list[lo:hi]
			go func(slice []*Client) {
				m := len(slice)
				if m == 0 {
					return
				}
				step := *hbInterval / time.Duration(m)
				if step <= 0 {
					step = time.Microsecond
				}
				batchSize := 1
				if step < time.Millisecond {
					batchSize = int(time.Millisecond / step)
					if batchSize > 200 {
						batchSize = 200
					}
				}
				for i := 0; !shuttingDown.Load(); {
					t0 := time.Now()
					for k := 0; k < batchSize && !shuttingDown.Load(); k++ {
						if slice[i].write(hb) == nil {
							atomic.AddInt64(&cHbSent, 1)
						}
						i = (i + 1) % m
					}
					sleep := step*time.Duration(batchSize) - time.Since(t0)
					if sleep > 0 {
						time.Sleep(sleep)
					}
				}
			}(sub)
		}
	}()
	if *ackEnabled {
		go func() {
			t := time.NewTicker(200 * time.Millisecond)
			defer t.Stop()
			for range t.C {
				if shuttingDown.Load() {
					return
				}
				for _, c := range list {
					c.flushAcks()
				}
			}
		}()
	}
}

// ---------- http ----------
var httpClient = &http.Client{
	Timeout: 15 * time.Second,
	Transport: &http.Transport{
		MaxIdleConns:        10000,
		MaxIdleConnsPerHost: 10000,
		IdleConnTimeout:     90 * time.Second,
		DialContext:         (&net.Dialer{Timeout: 5 * time.Second, KeepAlive: 30 * time.Second}).DialContext,
	},
}

type result struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data"`
}

func doJSON(method, path, token string, body any) (*result, int, error) {
	var rd io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, *httpBase+path, rd)
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set("accessToken", token)
	}
	resp, err := httpClient.Do(req)
	if err != nil {
		if ne, ok := err.(net.Error); ok && ne.Timeout() {
			return nil, 0, fmt.Errorf("timeout: %w", err)
		}
		return nil, 0, err
	}
	defer resp.Body.Close()
	noteUpstream(resp.Header.Get("X-Upstream"))
	data, _ := io.ReadAll(resp.Body)
	var r result
	if err := json.Unmarshal(data, &r); err != nil {
		return nil, resp.StatusCode, fmt.Errorf("http %d: %s", resp.StatusCode, string(data))
	}
	if r.Code != 200 {
		return &r, resp.StatusCode, fmt.Errorf("code %d: %s", r.Code, r.Message)
	}
	return &r, resp.StatusCode, nil
}

// global pacing
var paceStart time.Time
var paceN int64

func pace() {
	paceBefore(time.Time{})
}

func paceBefore(deadline time.Time) bool {
	if *qps <= 0 {
		return deadline.IsZero() || time.Now().Before(deadline)
	}
	n := atomic.AddInt64(&paceN, 1)
	t := paceStart.Add(time.Duration(float64(n) / *qps * float64(time.Second)))
	if !deadline.IsZero() && !t.Before(deadline) {
		return false
	}
	if d := time.Until(t); d > 0 {
		time.Sleep(d)
	}
	return deadline.IsZero() || time.Now().Before(deadline)
}

func makeContent(tag byte) string {
	prefix := fmt.Sprintf("%c:%d", tag, time.Now().UnixNano())
	if *msgSize <= len(prefix) {
		return prefix
	}
	padLen := *msgSize - len(prefix) - 1
	if padLen <= 0 {
		return prefix
	}
	return prefix + "|" + strings.Repeat("x", padLen)
}

var localSeq int64

var privateEvents *json.Encoder
var privateEventsMu sync.Mutex
var privateEventsDone bool

func recordPrivateEvent(event string, message msgData, localID string) {
	if privateEvents == nil {
		return
	}
	privateEventsMu.Lock()
	defer privateEventsMu.Unlock()
	if privateEventsDone {
		return
	}
	if err := privateEvents.Encode(map[string]any{
		"event": event, "messageId": message.Id.String(), "sender": message.SendId.String(),
		"recipient": message.RecvId.String(), "sequence": message.SeqNo.String(), "terminal": 0,
		"localId": localID,
	}); err != nil {
		log.Fatalf("write private trace: %v", err)
	}
}

func sendTagged(path, token string, body map[string]any, tag byte) bool {
	// Keep localId <= 32 chars (schema varchar(32))
	lid := strconv.FormatInt(atomic.AddInt64(&localSeq, 1), 36) + "-" + strconv.FormatInt(time.Now().UnixNano(), 36)
	if len(lid) > 30 {
		lid = lid[:30]
	}
	body["localId"] = lid
	body["type"] = 0
	body["content"] = makeContent(tag)
	st := time.Now()
	response, statusCode, err := doJSON("POST", path, token, body)
	lat := time.Since(st)
	if tag == 'm' {
		httpHist.Add(lat)
	}
	if err != nil {
		if tag == 'm' {
			atomic.AddInt64(&cSendFail, 1)
			if strings.HasPrefix(err.Error(), "timeout:") {
				atomic.AddInt64(&cSendTimeout, 1)
			}
			if statusCode == 429 || strings.Contains(err.Error(), "频繁") || strings.Contains(err.Error(), "限流") {
				atomic.AddInt64(&cSendRateLimited, 1)
			}
			noteErr("send: " + err.Error())
		}
		return false
	}
	if tag == 'w' {
		atomic.AddInt64(&cWarmupSendOK, 1)
	} else if tag == 'm' {
		atomic.AddInt64(&cSendOK, 1)
		if privateEvents != nil && path == "/message/private/send" {
			var message msgData
			if err := json.Unmarshal(response.Data, &message); err != nil {
				log.Fatalf("decode private send response for tracing: %v", err)
			}
			recordPrivateEvent("accepted", message, lid)
		}
	}
	return true
}

// ---------- reporting ----------
func reporter(stop chan struct{}) {
	t := time.NewTicker(5 * time.Second)
	defer t.Stop()
	var ls, lr, lg int64
	for {
		select {
		case <-stop:
			return
		case <-t.C:
			s, r, g := atomic.LoadInt64(&cSendOK), atomic.LoadInt64(&cRecvPrivate), atomic.LoadInt64(&cRecvGroup)
			log.Printf("conn=%d fail=%d closed=%d hb=%d/%d | send=%d (%.0f/s) fail=%d | recvP=%d (%.0f/s) recvG=%d (%.0f/s) ack=%d",
				atomic.LoadInt64(&cConnOK), atomic.LoadInt64(&cConnFail), atomic.LoadInt64(&cConnClosed),
				atomic.LoadInt64(&cHbSent), atomic.LoadInt64(&cHbPong),
				s, float64(s-ls)/5, atomic.LoadInt64(&cSendFail), r, float64(r-lr)/5, g, float64(g-lg)/5, atomic.LoadInt64(&cAckSent))
			ls, lr, lg = s, r, g
		}
	}
}

type drainStats struct {
	Total      time.Duration
	ActiveRecv time.Duration
	IdleWait   time.Duration
}

func drainWithStats(expected func() int64, got func() int64) drainStats {
	st := time.Now()
	last := got()
	lastChange := st
	for got() < expected() {
		time.Sleep(200 * time.Millisecond)
		if g := got(); g != last {
			last, lastChange = g, time.Now()
		}
		if time.Since(lastChange) > *drainWait {
			break
		}
	}
	end := time.Now()
	return drainStats{
		Total:      end.Sub(st),
		ActiveRecv: lastChange.Sub(st),
		IdleWait:   end.Sub(lastChange),
	}
}

func drain(expected func() int64, got func() int64) time.Duration {
	return drainWithStats(expected, got).Total
}

func wsURLDist(clients map[int64]*Client) map[string]int {
	dist := map[string]int{}
	for _, c := range clients {
		c.wmu.Lock()
		u := c.url
		c.wmu.Unlock()
		dist[u]++
	}
	return dist
}

func redactedArgs(args []string) []string {
	safe := append([]string(nil), args...)
	for i := 0; i < len(safe); i++ {
		arg := safe[i]
		name, _, inline := strings.Cut(strings.TrimLeft(arg, "-"), "=")
		if !strings.HasPrefix(arg, "-") || (name != "secret" && name != "pwd") {
			continue
		}
		if inline {
			safe[i] = arg[:strings.IndexByte(arg, '=')+1] + "[redacted]"
		} else if i+1 < len(safe) {
			i++
			safe[i] = "[redacted]"
		}
	}
	return safe
}

func summary(extra map[string]any) {
	errs := map[string]int64{}
	errSample.Range(func(k, v any) bool { errs[k.(string)] = atomic.LoadInt64(v.(*int64)); return true })
	keys := make([]string, 0, len(errs))
	for k := range errs {
		keys = append(keys, k)
	}
	sort.Slice(keys, func(i, j int) bool { return errs[keys[i]] > errs[keys[j]] })
	if len(keys) > 10 {
		keys = keys[:10]
	}
	topErr := map[string]int64{}
	for _, k := range keys {
		topErr[k] = errs[k]
	}
	up := map[string]int64{}
	upstreamDist.Range(func(k, v any) bool { up[k.(string)] = atomic.LoadInt64(v.(*int64)); return true })

	hbSent := atomic.LoadInt64(&cHbSent)
	hbPong := atomic.LoadInt64(&cHbPong)
	hbRate := 0.0
	if hbSent > 0 {
		hbRate = float64(hbPong) / float64(hbSent)
		if hbRate > 1.0 {
			hbRate = 1.0
		}
	}

	sendAttempts := cSendOK + cSendFail
	sendRejectRate := 0.0
	sendFailRate := 0.0
	if sendAttempts > 0 {
		sendRejectRate = float64(cSendRateLimited) / float64(sendAttempts)
		sendFailRate = float64(cSendFail) / float64(sendAttempts)
	}
	gotTotal := cRecvPrivate + cRecvGroup
	unreceived := cExpected - gotTotal
	if unreceived < 0 {
		unreceived = 0
	}

	res := map[string]any{
		"time": time.Now().Format(time.RFC3339), "mode": *mode, "label": *label, "args": redactedArgs(os.Args[1:]),
		"conn_ok": cConnOK, "conn_fail": cConnFail, "conn_closed": cConnClosed,
		"hb_sent": hbSent, "hb_pong": hbPong, "hb_success_rate": hbRate,
		"warmup_send_ok": cWarmupSendOK, "warmup_recv_group": cWarmupRecvGroup, "warmup_recv_private": cWarmupRecvPrivate,
		"send_total_attempts": sendAttempts, "send_ok": cSendOK, "send_fail": cSendFail,
		"send_timeout": cSendTimeout, "send_rate_limited": cSendRateLimited,
		"send_reject_rate": sendRejectRate, "send_fail_rate": sendFailRate,
		"recv_private": cRecvPrivate, "recv_group": cRecvGroup, "sync_hints_recv": atomic.LoadInt64(&cSyncHintsRecv),
		"ack_sent": cAckSent, "expected": cExpected, "unreceived_count": unreceived,
		"upstream_dist": up,
		"connect_latency": connHist.Snapshot(), "http_latency": httpHist.Snapshot(), "e2e_latency": e2eHist.Snapshot(),
		"errors": topErr,
	}
	for k, v := range extra {
		res[k] = v
	}
	b, _ := json.MarshalIndent(res, "", "  ")
	fmt.Println(string(b))
	if f, err := os.OpenFile(*outFile, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0644); err == nil {
		bb, _ := json.Marshal(res)
		f.Write(append(bb, '\n'))
		f.Close()
	}
}

func friendsOf(uid int64) []int64 {
	idx := uid - *from
	half := int64(*friends / 2)
	out := make([]int64, 0, *friends)
	for k := int64(1); k <= half; k++ {
		out = append(out, *from+(idx+k)%*ringSize, *from+(idx-k+*ringSize)%*ringSize)
	}
	return out
}

type groupDef struct {
	Id      int64   `json:"id"`
	Members []int64 `json:"members"`
}

func main() {
	flag.Parse()
	if *privateTrace != "" {
		if *mode != "mixed" {
			log.Fatal("-private-trace requires -mode mixed")
		}
		file, err := os.OpenFile(*privateTrace, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			log.Fatalf("open private trace: %v", err)
		}
		defer file.Close()
		privateEvents = json.NewEncoder(file)
	}
	runStartNs = time.Now().UnixNano()
	log.SetFlags(log.Ltime | log.Lmicroseconds)
	stop := make(chan struct{})
	go reporter(stop)
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGINT, syscall.SIGTERM)

	switch *mode {
	case "p5":
		if err := runP5Scenario(); err != nil {
			log.Fatal(err)
		}
	case "conn":
		st := time.Now()
		clients := connectAll(*from, *to)
		elapsed := time.Since(st)
		startHeartbeat(clients)
		log.Printf("holding %d connections for %v", len(clients), *hold)
		select {
		case <-time.After(*hold):
		case <-sig:
		}
		shuttingDown.Store(true)
		alive := cConnOK - atomic.LoadInt64(&cConnClosed)
		summary(map[string]any{
			"connect_seconds": elapsed.Seconds(),
			"connect_rate":    float64(cConnOK) / elapsed.Seconds(),
			"alive_at_end":    alive,
			"hold_seconds":    hold.Seconds(),
			"ws_url_dist":     wsURLDist(clients),
		})

	case "mixed":
		st := time.Now()
		clients := connectAll(*from, *to)
		elapsed := time.Since(st)
		startHeartbeat(clients)
		time.Sleep(2 * time.Second)

		// Choose active users (must be within friend ring [from..from+ringSize-1] so private sends succeed)
		activeUsers := make([]*Client, 0)
		maxActive := int(float64(len(clients)) * *activeRatio)
		if maxActive < 1 {
			maxActive = 1
		}
		for uid := *from; uid <= *to && len(activeUsers) < maxActive; uid++ {
			if uid < *from+*ringSize {
				if c := clients[uid]; c != nil {
					activeUsers = append(activeUsers, c)
				}
			}
		}
		// If activeRatio requires more than ringSize, wrap senders over ring users
		log.Printf("mixed mode: total_conn=%d active_senders=%d (ratio=%.2f) hold=%v qps=%.1f churn=%.1f/s",
			len(clients), len(activeUsers), *activeRatio, *hold, *qps, *churnRate)

		paceStart = time.Now()
		steadyStart := time.Now()
		deadline := steadyStart.Add(*hold)
		var wg sync.WaitGroup

		// Active private message senders
		for _, c := range activeUsers {
			wg.Add(1)
			go func(c *Client) {
				defer wg.Done()
				fs := friendsOf(c.uid)
				if len(fs) == 0 {
					return
				}
				idx := 0
				for time.Now().Before(deadline) && !shuttingDown.Load() {
					if !paceBefore(deadline) {
						break
					}
					if sendTagged("/message/private/send", c.token, map[string]any{"recvId": fs[idx%len(fs)]}, 'm') {
						atomic.AddInt64(&cExpected, 1)
					}
					idx++
				}
			}(c)
		}

		// Optional periodic reconnect churn
		var churnCount int64
		if *churnRate > 0 {
			urls := strings.Split(*wsList, ",")
			churnList := make([]*Client, 0, len(clients))
			for _, c := range clients {
				if c.uid >= *from+*ringSize {
					churnList = append(churnList, c)
				}
			}
			if len(churnList) == 0 {
				for _, c := range clients {
					churnList = append(churnList, c)
				}
			}
			wg.Add(1)
			go func() {
				defer wg.Done()
				tick := time.NewTicker(time.Duration(float64(time.Second) / *churnRate))
				defer tick.Stop()
				idx := 0
				for {
					select {
					case <-tick.C:
						if time.Now().After(deadline) || shuttingDown.Load() {
							return
						}
						c := churnList[idx%len(churnList)]
						idx++
						c.allURLs = urls
						if c.reconnecting.CompareAndSwap(false, true) {
							c.wmu.Lock()
							old := c.conn
							c.wmu.Unlock()
							if old != nil {
								go c.handleReconnect(old, 0, false)
								atomic.AddInt64(&churnCount, 1)
							} else {
								c.reconnecting.Store(false)
							}
						}
					}
				}
			}()
		}

		wg.Wait()
		sendElapsed := time.Since(steadyStart)
		settleUntil := time.Now().Add(*settle)
		d := drain(func() int64 { return atomic.LoadInt64(&cExpected) }, func() int64 { return atomic.LoadInt64(&cRecvPrivate) })
		if remaining := time.Until(settleUntil); remaining > 0 {
			time.Sleep(remaining)
		}
		shuttingDown.Store(true)
		privateEventsMu.Lock()
		privateEventsDone = true
		privateEventsMu.Unlock()
		summary(map[string]any{
			"connect_seconds": elapsed.Seconds(),
			"active_ratio":    *activeRatio,
			"active_senders":  len(activeUsers),
			"send_seconds":    sendElapsed.Seconds(),
			"send_qps":        float64(cSendOK) / sendElapsed.Seconds(),
			"drain_seconds":   d.Seconds(),
			"deliver_rate":    float64(cRecvPrivate) / (sendElapsed + d).Seconds(),
			"loss":            cExpected - cRecvPrivate,
			"churn_triggered": churnCount,
			"reconnect_ok":    atomic.LoadInt64(&cReconnectOK),
			"reconnect_fail":  atomic.LoadInt64(&cReconnectFail),
			"ws_url_dist":     wsURLDist(clients),
		})

	case "private":
		clients := connectAll(*from, *to)
		startHeartbeat(clients)
		time.Sleep(2 * time.Second)
		paceStart = time.Now()
		st := time.Now()
		var wg sync.WaitGroup
		for uid, c := range clients {
			wg.Add(1)
			go func(uid int64, c *Client) {
				defer wg.Done()
				fs := friendsOf(uid)
				for r := 0; r < *rounds; r++ {
					for _, f := range fs {
						pace()
						if sendTagged("/message/private/send", c.token, map[string]any{"recvId": f}, 'm') {
							atomic.AddInt64(&cExpected, 1)
						}
					}
				}
			}(uid, c)
		}
		wg.Wait()
		sendElapsed := time.Since(st)
		d := drain(func() int64 { return atomic.LoadInt64(&cExpected) }, func() int64 { return atomic.LoadInt64(&cRecvPrivate) })
		time.Sleep(time.Second)
		shuttingDown.Store(true)
		total := time.Since(st)
		summary(map[string]any{
			"send_seconds":  sendElapsed.Seconds(),
			"send_qps":      float64(cSendOK) / sendElapsed.Seconds(),
			"total_seconds": total.Seconds(),
			"drain_seconds": d.Seconds(),
			"deliver_rate":  float64(cRecvPrivate) / total.Seconds(),
			"loss":          cExpected - cRecvPrivate,
			"ws_url_dist":   wsURLDist(clients),
		})

	case "group":
		raw, err := os.ReadFile(*groupFile)
		if err != nil {
			log.Fatal(err)
		}
		var all []groupDef
		if err := json.Unmarshal(raw, &all); err != nil {
			log.Fatal(err)
		}
		var gs []groupDef
		for _, g := range all {
			if len(g.Members) == *groupSize {
				gs = append(gs, g)
				if *maxGroups > 0 && len(gs) >= *maxGroups {
					break
				}
			}
		}
		if len(gs) == 0 {
			log.Fatalf("no groups of size %d", *groupSize)
		}

		// Determine which members are online (senders are always included in online set if onlineRatio > 0, or separate)
		needMap := map[int64]bool{}
		onlinePerGroup := make([]int64, len(gs))
		for gi, g := range gs {
			onlineCount := int(float64(len(g.Members)) * *onlineRatio)
			if onlineCount < 1 {
				onlineCount = 1
			}
			if onlineCount > len(g.Members) {
				onlineCount = len(g.Members)
			}
			for i := 0; i < onlineCount; i++ {
				needMap[g.Members[i]] = true
			}
			onlinePerGroup[gi] = int64(onlineCount)
		}
		uids := make([]int64, 0, len(needMap))
		for u := range needMap {
			uids = append(uids, u)
		}
		sort.Slice(uids, func(i, j int) bool { return uids[i] < uids[j] })
		log.Printf("%d groups of size %d (onlineRatio=%.2f -> %d unique online users)", len(gs), *groupSize, *onlineRatio, len(uids))

		clients := connectList(uids)
		startHeartbeat(clients)
		time.Sleep(2 * time.Second)

		// Build sender list (tokens work even if sender > onlineCount, though senders are members[0..senders-1])
		type senderTask struct {
			gid           int64
			uid           int64
			token         string
			onlineFanout  int64
		}
		var tasks []senderTask
		for gi, g := range gs {
			// Count how many members of g are actually connected
			actualOnline := int64(0)
			for _, m := range g.Members {
				if clients[m] != nil {
					actualOnline++
				}
			}
			for s := 0; s < *senders && s < len(g.Members); s++ {
				uid := g.Members[s]
				tok := mintToken(uid)
				if c := clients[uid]; c != nil {
					tok = c.token
				}
				fan := actualOnline
				if clients[uid] != nil {
					fan-- // sender does not receive own group echo on same terminal
				}
				tasks = append(tasks, senderTask{gid: g.Id, uid: uid, token: tok, onlineFanout: fan})
			}
			_ = gi
		}

		// Warmup phase (if configured; honors -qps so warmup does not saturate gateway before steady state)
		if *warmupDur > 0 {
			log.Printf("group warmup for %v with %d senders (qps=%.1f)...", *warmupDur, len(tasks), *qps)
			paceStart = time.Now()
			atomic.StoreInt64(&paceN, 0)
			wEnd := time.Now().Add(*warmupDur)
			var wwg sync.WaitGroup
			for _, t := range tasks {
				wwg.Add(1)
				go func(t senderTask) {
					defer wwg.Done()
					for time.Now().Before(wEnd) && !shuttingDown.Load() {
						pace()
						if time.Now().After(wEnd) {
							break
						}
						sendTagged("/message/group/send", t.token, map[string]any{"groupId": t.gid}, 'w')
					}
				}(t)
			}
			wwg.Wait()
			// Brief settle so warmup traffic clears pipeline before steady measurement
			time.Sleep(2 * time.Second)
			log.Printf("warmup done: warmup_send_ok=%d warmup_recv_group=%d", atomic.LoadInt64(&cWarmupSendOK), atomic.LoadInt64(&cWarmupRecvGroup))
		}

		// Steady-state measurement
		paceStart = time.Now()
		atomic.StoreInt64(&paceN, 0)
		st := time.Now()
		var wg sync.WaitGroup
		if *steadyDur > 0 {
			deadline := st.Add(*steadyDur)
			for _, t := range tasks {
				wg.Add(1)
				go func(t senderTask) {
					defer wg.Done()
					for time.Now().Before(deadline) && !shuttingDown.Load() {
						if *burstEvery > 0 {
							elapsedInCycle := time.Since(st) % *burstEvery
							if elapsedInCycle > *burstEvery/2 {
								time.Sleep(*burstEvery - elapsedInCycle)
								if time.Now().After(deadline) {
									break
								}
							}
						}
						pace()
						if time.Now().After(deadline) {
							break
						}
						if sendTagged("/message/group/send", t.token, map[string]any{"groupId": t.gid}, 'm') {
							atomic.AddInt64(&cExpected, t.onlineFanout)
						}
					}
				}(t)
			}
		} else {
			for _, t := range tasks {
				wg.Add(1)
				go func(t senderTask) {
					defer wg.Done()
					for r := 0; r < *rounds; r++ {
						pace()
						if sendTagged("/message/group/send", t.token, map[string]any{"groupId": t.gid}, 'm') {
							atomic.AddInt64(&cExpected, t.onlineFanout)
						}
					}
				}(t)
			}
		}
		wg.Wait()
		sendElapsed := time.Since(st)
		recvAtSendEnd := atomic.LoadInt64(&cRecvGroup)
		ds := drainWithStats(func() int64 { return atomic.LoadInt64(&cExpected) }, func() int64 { return atomic.LoadInt64(&cRecvGroup) })
		total := time.Since(st)
		closeStart := time.Now()
		shuttingDown.Store(true)
		closeElapsed := time.Since(closeStart)

		exp := atomic.LoadInt64(&cExpected)
		got := atomic.LoadInt64(&cRecvGroup)
		comp := 0.0
		if exp > 0 {
			comp = float64(got) / float64(exp)
		}
		summary(map[string]any{
			"group_size":                *groupSize,
			"groups":                    len(gs),
			"online_ratio":              *onlineRatio,
			"online_clients":            len(clients),
			"senders_total":             len(tasks),
			"msg_size":                  *msgSize,
			"warmup_seconds":            warmupDur.Seconds(),
			"send_seconds":              sendElapsed.Seconds(),
			"send_qps":                  float64(cSendOK) / sendElapsed.Seconds(),
			"recv_during_send":          recvAtSendEnd,
			"steady_delivery_rate":      float64(recvAtSendEnd) / sendElapsed.Seconds(),
			"total_seconds":             total.Seconds(),
			"drain_seconds":             ds.Total.Seconds(),
			"drain_active_recv_seconds": ds.ActiveRecv.Seconds(),
			"drain_idle_wait_seconds":   ds.IdleWait.Seconds(),
			"close_cleanup_seconds":     closeElapsed.Seconds(),
			"push_rate":                 float64(got) / total.Seconds(),
			"delivery_completeness":     comp,
			"loss":                      exp - got,
			"ws_url_dist":               wsURLDist(clients),
		})

	case "login", "pull":
		st := time.Now()
		deadline := st.Add(*dur)
		var wg sync.WaitGroup
		var next int64 = *from - 1
		for i := 0; i < *conc; i++ {
			wg.Add(1)
			go func() {
				defer wg.Done()
				for time.Now().Before(deadline) {
					uid := atomic.AddInt64(&next, 1)
					if uid > *to {
						uid = *from + (uid-*from)%(*to-*from+1)
					}
					t0 := time.Now()
					var err error
					if *mode == "login" {
						_, _, err = doJSON("POST", "/login", "", map[string]any{"terminal": 0, "userName": fmt.Sprintf("u%d", uid), "password": *password})
					} else {
						_, _, err = doJSON("GET", "/message/private/loadOfflineMessage?minId=0", mintToken(uid), nil)
					}
					httpHist.Add(time.Since(t0))
					if err != nil {
						atomic.AddInt64(&cSendFail, 1)
						noteErr(*mode + ": " + err.Error())
					} else {
						atomic.AddInt64(&cSendOK, 1)
					}
				}
			}()
		}
		wg.Wait()
		el := time.Since(st)
		summary(map[string]any{"seconds": el.Seconds(), "qps": float64(cSendOK) / el.Seconds(), "concurrency": *conc})

	case "drain":
		trackDrainDetails = true
		urls := strings.Split(*wsList, ",")
		clients := connectAll(*from, *to)
		initialDist := wsURLDist(clients)
		targetInitial := 0
		for _, c := range clients {
			c.allURLs = urls
			c.autoReconnect = true
			if *drainMatch != "" && strings.Contains(c.initialURL, *drainMatch) {
				targetInitial++
			}
		}
		startHeartbeat(clients)
		time.Sleep(2 * time.Second)
		log.Printf("DRAIN_READY clients=%d target_on_drain_node=%d urls=%d duration=%v", len(clients), targetInitial, len(urls), *dur)

		// Per-second send/recv/reconnect timeline
		type secSample struct {
			Sec        int   `json:"sec"`
			SendDelta  int64 `json:"send"`
			RecvDelta  int64 `json:"recv"`
			ReconnOK   int64 `json:"reconn_ok"`
			ReconnFail int64 `json:"reconn_fail"`
			Closed     int64 `json:"closed"`
		}
		var timeline []secSample
		var tlMu sync.Mutex
		tlDone := make(chan struct{})
		go func() {
			t := time.NewTicker(time.Second)
			defer t.Stop()
			var prevS, prevR int64
			sec := 0
			for {
				select {
				case <-tlDone:
					return
				case <-t.C:
					sec++
					s := atomic.LoadInt64(&cSendOK)
					r := atomic.LoadInt64(&cRecvPrivate)
					tlMu.Lock()
					timeline = append(timeline, secSample{
						Sec:        sec,
						SendDelta:  s - prevS,
						RecvDelta:  r - prevR,
						ReconnOK:   atomic.LoadInt64(&cReconnectOK),
						ReconnFail: atomic.LoadInt64(&cReconnectFail),
						Closed:     atomic.LoadInt64(&cConnClosed),
					})
					tlMu.Unlock()
					prevS, prevR = s, r
				}
			}
		}()

		// Active senders (limit to users in friend ring [1..ringSize] so friend check succeeds)
		sendClients := make([]*Client, 0)
		for uid := *from; uid <= *to && uid <= *ringSize; uid++ {
			if c := clients[uid]; c != nil {
				sendClients = append(sendClients, c)
			}
		}

		paceStart = time.Now()
		st := time.Now()
		deadline := st.Add(*dur)
		var wg sync.WaitGroup
		for _, c := range sendClients {
			wg.Add(1)
			go func(c *Client) {
				defer wg.Done()
				allFs := friendsOf(c.uid)
				fs := make([]int64, 0, len(allFs))
				for _, f := range allFs {
					if clients[f] != nil {
						fs = append(fs, f)
					}
				}
				if len(fs) == 0 {
					return
				}
				idx := 0
				for time.Now().Before(deadline) && !shuttingDown.Load() {
					pace()
					if time.Now().After(deadline) {
						break
					}
					if sendTagged("/message/private/send", c.token, map[string]any{"recvId": fs[idx%len(fs)]}, 'm') {
						atomic.AddInt64(&cExpected, 1)
					}
					idx++
				}
			}(c)
		}
		wg.Wait()
		sendElapsed := time.Since(st)
		d := drain(func() int64 { return atomic.LoadInt64(&cExpected) }, func() int64 { return atomic.LoadInt64(&cRecvPrivate) })
		close(tlDone)

		// Post-migration verification probe: send 1 real message to migrated clients (in ring) & verify WS delivery!
		probeTarget, probeSent, probeRecv := 0, 0, 0
		migratedTotal, migratedOnHealthy := 0, 0
		for _, c := range clients {
			if c.migrated.Load() {
				migratedTotal++
				c.wmu.Lock()
				cur := c.url
				c.wmu.Unlock()
				if *drainMatch == "" || !strings.Contains(cur, *drainMatch) {
					migratedOnHealthy++
				}
			}
		}
		if *probeAfterDrain {
			var probed []*Client
			for _, c := range sendClients {
				if c.migrated.Load() {
					probed = append(probed, c)
				}
			}
			probeTarget = len(probed)
			var pwg sync.WaitGroup
			pSem := make(chan struct{}, 64)
			var pSentCnt int64
			for _, target := range probed {
				fs := friendsOf(target.uid)
				if len(fs) == 0 {
					continue
				}
				sender := clients[fs[0]]
				if sender == nil {
					continue
				}
				pSem <- struct{}{}
				pwg.Add(1)
				go func(s *Client, recvUid int64) {
					defer pwg.Done()
					defer func() { <-pSem }()
					if sendTagged("/message/private/send", s.token, map[string]any{"recvId": recvUid}, 'p') {
						atomic.AddInt64(&pSentCnt, 1)
					}
				}(sender, target.uid)
			}
			pwg.Wait()
			probeSent = int(pSentCnt)
			// Wait up to 5s for all probes to arrive on migrated WS connections
			for w := 0; w < 25; w++ {
				got := 0
				for _, c := range probed {
					if c.probeReceived.Load() {
						got++
					}
				}
				probeRecv = got
				if probeRecv >= probeSent {
					break
				}
				time.Sleep(200 * time.Millisecond)
			}
		}

		// Optional sync recovery check (for SIGKILL comparison)
		syncPullReqs := int64(0)
		syncRecoveredMsgs := int64(0)
		if *syncRecover && atomic.LoadInt64(&cExpected) > atomic.LoadInt64(&cRecvPrivate) {
			var swg sync.WaitGroup
			sSem := make(chan struct{}, 32)
			for _, c := range sendClients {
				fs := friendsOf(c.uid)
				for _, f := range fs {
					sSem <- struct{}{}
					swg.Add(1)
					go func(c *Client, fid int64) {
						defer swg.Done()
						defer func() { <-sSem }()
						atomic.AddInt64(&syncPullReqs, 1)
						res, _, err := doJSON("POST", "/message/private/sync", c.token, map[string]any{
							"friendId": fid, "fromSeqNo": 1, "limit": 100,
						})
						if err != nil || res == nil {
							return
						}
						var payload struct {
							Messages []struct {
								Id      int64  `json:"id"`
								RecvId  int64  `json:"recvId"`
								Content string `json:"content"`
							} `json:"messages"`
						}
						if json.Unmarshal(res.Data, &payload) == nil {
							c.rmu.Lock()
							for _, pm := range payload.Messages {
								ptag, pts, pok := parseContent(pm.Content)
								if pm.RecvId == c.uid && ptag == 'm' && pok && pts >= st.UnixNano() {
									if _, seen := c.seenMsgIds[pm.Id]; !seen {
										c.seenMsgIds[pm.Id] = struct{}{}
										atomic.AddInt64(&syncRecoveredMsgs, 1)
									}
								}
							}
							c.rmu.Unlock()
						}
					}(c, f)
				}
			}
			swg.Wait()
		}

		shuttingDown.Store(true)
		total := time.Since(st)
		finalDist := wsURLDist(clients)
		exp := atomic.LoadInt64(&cExpected)
		got := atomic.LoadInt64(&cRecvPrivate)
		finalComplete := got + syncRecoveredMsgs
		finalRate := 1.0
		if exp > 0 {
			finalRate = float64(finalComplete) / float64(exp)
		}

		summary(map[string]any{
			"send_seconds":         sendElapsed.Seconds(),
			"send_qps":             float64(cSendOK) / sendElapsed.Seconds(),
			"total_seconds":        total.Seconds(),
			"drain_seconds":        d.Seconds(),
			"deliver_rate":         float64(got) / total.Seconds(),
			"loss_realtime":        exp - got,
			"dup_recv":             atomic.LoadInt64(&cRecvDup),
			"out_of_order_recv":    atomic.LoadInt64(&cRecvOutOfOrder),
			"target_on_drain_node": targetInitial,
			"reconnect_signals":    atomic.LoadInt64(&cReconnectSignals),
			"reconnect_ok":         atomic.LoadInt64(&cReconnectOK),
			"reconnect_fail":       atomic.LoadInt64(&cReconnectFail),
			"migrated_total":       migratedTotal,
			"migrated_on_healthy":  migratedOnHealthy,
			"probe_target":         probeTarget,
			"probe_sent":           probeSent,
			"probe_verified_recv":  probeRecv,
			"sync_pull_reqs":       syncPullReqs,
			"sync_recovered_msgs":  syncRecoveredMsgs,
			"final_completeness":   finalRate,
			"reconnect_latency":    reconnectHist.Snapshot(),
			"initial_ws_dist":      initialDist,
			"final_ws_dist":        finalDist,
			"timeline":             timeline,
		})
	}
	close(stop)
}
