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
	mode        = flag.String("mode", "conn", "conn|private|group|login|pull|drain")
	httpBase    = flag.String("http", "http://172.27.0.4:8888", "platform base url")
	wsList      = flag.String("ws", "ws://172.27.0.4:8878/im", "comma separated ws urls (spread source ports)")
	secret      = flag.String("secret", "MIIBIjANBgkq", "jwt access token secret")
	from        = flag.Int64("from", 1, "first user id")
	to          = flag.Int64("to", 100, "last user id")
	connRate    = flag.Int("rate", 2000, "ws connects per second")
	hold        = flag.Duration("hold", 0, "conn mode: hold time after all connected")
	hbInterval  = flag.Duration("hb", 20*time.Second, "heartbeat interval")
	friends     = flag.Int("friends", 50, "private: friends per user (ring, must match seed)")
	ringSize    = flag.Int64("ring", 1000, "private: users in friend ring (must match seed)")
	rounds      = flag.Int("rounds", 10, "messages per friend (private) / per sender (group)")
	qps         = flag.Float64("qps", 0, "global send rate limit (0 = unlimited)")
	conc        = flag.Int("c", 100, "login/pull concurrency")
	dur         = flag.Duration("d", 30*time.Second, "login/pull duration")
	groupFile   = flag.String("groups", "groups.json", "group: group definition file")
	groupSize   = flag.Int("gsize", 100, "group: pick groups of this size")
	senders     = flag.Int("senders", 10, "group: senders per group")
	padding     = flag.Int("pad", 0, "extra content bytes")
	drainWait   = flag.Duration("drain", 30*time.Second, "max wait for pending deliveries")
	ackEnabled  = flag.Bool("ack", true, "send delivery ack for private messages")
	outFile     = flag.String("out", "results.jsonl", "append json summary here")
	label       = flag.String("label", "", "label for result")
	password    = flag.String("pwd", "123456", "login password")
	bindPorts   = flag.Bool("bindports", false, "pick source ports explicitly per ws url (avoids kernel ephemeral port search cost beyond ~100k conns)")
)

// ---------- histogram (10us buckets, up to 60s) ----------
const bucketUs = 10
const maxBuckets = 6_000_000

type Hist struct {
	b     []uint64
	count uint64
	sum   uint64
	max   uint64
}

func NewHist() *Hist { return &Hist{b: make([]uint64, maxBuckets+1)} }
func (h *Hist) Add(d time.Duration) {
	us := uint64(d.Microseconds())
	if d < 0 {
		us = 0
	}
	i := us / bucketUs
	if i > maxBuckets {
		i = maxBuckets
	}
	atomic.AddUint64(&h.b[i], 1)
	atomic.AddUint64(&h.count, 1)
	atomic.AddUint64(&h.sum, us)
	for {
		m := atomic.LoadUint64(&h.max)
		if us <= m || atomic.CompareAndSwapUint64(&h.max, m, us) {
			break
		}
	}
}
func (h *Hist) Snapshot() map[string]float64 {
	n := atomic.LoadUint64(&h.count)
	r := map[string]float64{"count": float64(n)}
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
			r[names[qi]+"_ms"] = float64((uint64(i)+1)*bucketUs) / 1000
			qi++
		}
		if qi == len(qs) {
			break
		}
	}
	r["avg_ms"] = float64(atomic.LoadUint64(&h.sum)) / float64(n) / 1000
	r["max_ms"] = float64(atomic.LoadUint64(&h.max)) / 1000
	return r
}

// ---------- jwt ----------
func b64(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }
func mintToken(uid int64) string {
	info, _ := json.Marshal(map[string]any{"userId": uid, "terminal": 0, "userName": fmt.Sprintf("u%d", uid), "nickName": fmt.Sprintf("u%d", uid)})
	hdr := b64([]byte(`{"alg":"HS256","typ":"JWT"}`))
	pl, _ := json.Marshal(map[string]any{"aud": strconv.FormatInt(uid, 10), "info": string(info), "exp": time.Now().Add(24 * time.Hour).Unix()})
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
	cSendOK, cSendFail              int64
	cRecvPrivate, cRecvGroup        int64
	cAckSent                        int64
	cExpected                       int64
	cHbSent                         int64
	connHist                        = NewHist()
	reconnectHist                   = NewHist()
	httpHist                        = NewHist()
	e2eHist                         = NewHist()
	errSample                       sync.Map
)

func noteErr(k string) {
	if len(k) > 160 {
		k = k[:160]
	}
	v, _ := errSample.LoadOrStore(k, new(int64))
	atomic.AddInt64(v.(*int64), 1)
}

// ---------- ws client ----------
type Client struct {
	uid           int64
	token         string
	conn          *websocket.Conn
	url           string
	allURLs       []string
	autoReconnect bool
	reconnecting  atomic.Bool
	wmu           sync.Mutex
	amu           sync.Mutex
	acks          []int64
}

var dialer = &websocket.Dialer{HandshakeTimeout: 15 * time.Second, ReadBufferSize: 2048, WriteBufferSize: 1024,
	NetDialContext: (&net.Dialer{Timeout: 10 * time.Second}).DialContext}

// Explicit source port per destination: the same port is reused for every ws url (distinct 4-tuples),
// so one source IP can hold (portHi-portLo) connections per url without the kernel scanning for a free port.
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
	nd := &net.Dialer{Timeout: 10 * time.Second, LocalAddr: &net.TCPAddr{Port: portLo + p},
		Control: func(network, address string, c syscall.RawConn) error {
			var serr error
			err := c.Control(func(fd uintptr) {
				serr = syscall.SetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_REUSEADDR, 1)
			})
			if err != nil {
				return err
			}
			return serr
		}}
	return &websocket.Dialer{HandshakeTimeout: dialer.HandshakeTimeout, ReadBufferSize: dialer.ReadBufferSize,
		WriteBufferSize: dialer.WriteBufferSize, NetDialContext: nd.DialContext}
}

type inMsg struct {
	Cmd  int             `json:"cmd"`
	Data json.RawMessage `json:"data"`
}
type msgData struct {
	Id      json.Number `json:"id"`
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
	c := &Client{uid: uid, token: mintToken(uid), url: url}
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

func parseTs(content string) (int64, bool) {
	if !strings.HasPrefix(content, "b:") {
		return 0, false
	}
	s := content[2:]
	if i := strings.IndexByte(s, '|'); i >= 0 {
		s = s[:i]
	}
	v, err := strconv.ParseInt(s, 10, 64)
	return v, err == nil
}

func (c *Client) handleReconnect(oldConn *websocket.Conn, maxDelayMs int64) {
	if maxDelayMs > 0 {
		time.Sleep(time.Duration(rand.Int63n(maxDelayMs)) * time.Millisecond)
	}
	if shuttingDown.Load() {
		c.reconnecting.Store(false)
		return
	}
	t0 := time.Now()
	oldConn.Close()

	// Prefer switching away from the draining endpoint first
	c.wmu.Lock()
	curURL := c.url
	urls := c.allURLs
	c.wmu.Unlock()
	candidates := make([]string, 0, len(urls))
	for _, u := range urls {
		if u != curURL {
			candidates = append(candidates, u)
		}
	}
	if curURL != "" {
		candidates = append(candidates, curURL)
	}

	var newConn *websocket.Conn
	var chosen string
	var lastErr error
	for attempt := 0; attempt < 15 && !shuttingDown.Load(); attempt++ {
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
	atomic.AddInt64(&cReconnectOK, 1)
	reconnectHist.Add(time.Since(t0))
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
					go c.handleReconnect(conn, 0)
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
			if ts, ok := parseTs(d.Content); ok {
				e2eHist.Add(time.Duration(time.Now().UnixNano() - ts))
			}
			if m.Cmd == 3 {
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
					go c.handleReconnect(conn, rd.MaxDelayMs)
				}
			}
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

var shuttingDown atomic.Bool

// connect users [from,to] with rate limit; returns clients map
func connectAll(fromId, toId int64) map[int64]*Client {
	urls := strings.Split(*wsList, ",")
	clients := make(map[int64]*Client, toId-fromId+1)
	var mu sync.Mutex
	var wg sync.WaitGroup
	total := toId - fromId + 1
	interval := time.Second / time.Duration(*connRate)
	start := time.Now()
	sem := make(chan struct{}, 2000)
	// connected clients must keep heartbeating while the rest are still connecting,
	// otherwise a long connect phase exceeds the server's 60s reader-idle timeout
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
	for i := int64(0); i < total; i++ {
		uid := fromId + i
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
				time.Sleep(time.Duration(500+rand.Intn(1000)) * time.Millisecond)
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
		}(uid, urls[int(i)%len(urls)])
	}
	wg.Wait()
	log.Printf("connect done: ok=%d fail=%d in %.1fs (%.0f/s)", cConnOK, cConnFail, time.Since(start).Seconds(),
		float64(cConnOK)/time.Since(start).Seconds())
	return clients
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
		step := *hbInterval / time.Duration(n)
		if step <= 0 {
			step = time.Microsecond
		}
		for i := 0; ; i = (i + 1) % n {
			if shuttingDown.Load() {
				return
			}
			if list[i].write(hb) == nil {
				atomic.AddInt64(&cHbSent, 1)
			}
			if step >= time.Millisecond {
				time.Sleep(step)
			} else if i%1000 == 0 {
				time.Sleep(step * 1000)
			}
		}
	}()
	if *ackEnabled {
		go func() {
			t := time.NewTicker(200 * time.Millisecond)
			for range t.C {
				for _, c := range list {
					c.flushAcks()
				}
			}
		}()
	}
}

// ---------- http ----------
var httpClient = &http.Client{Timeout: 30 * time.Second, Transport: &http.Transport{
	MaxIdleConns: 10000, MaxIdleConnsPerHost: 10000, IdleConnTimeout: 90 * time.Second,
	DialContext: (&net.Dialer{Timeout: 5 * time.Second, KeepAlive: 30 * time.Second}).DialContext}}

type result struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data"`
}

func doJSON(method, path, token string, body any) (*result, error) {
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
		return nil, err
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(resp.Body)
	var r result
	if err := json.Unmarshal(data, &r); err != nil {
		return nil, fmt.Errorf("http %d: %s", resp.StatusCode, string(data))
	}
	if r.Code != 200 {
		return &r, fmt.Errorf("code %d: %s", r.Code, r.Message)
	}
	return &r, nil
}

// global pacing
var paceStart time.Time
var paceN int64

func pace() {
	if *qps <= 0 {
		return
	}
	n := atomic.AddInt64(&paceN, 1)
	t := paceStart.Add(time.Duration(float64(n) / *qps * float64(time.Second)))
	if d := time.Until(t); d > 0 {
		time.Sleep(d)
	}
}

func content() string {
	s := "b:" + strconv.FormatInt(time.Now().UnixNano(), 10)
	if *padding > 0 {
		s += "|" + strings.Repeat("x", *padding)
	}
	return s
}

var localSeq int64

func send(path, token string, body map[string]any) {
	body["localId"] = strconv.FormatInt(atomic.AddInt64(&localSeq, 1), 10) + "-" + strconv.FormatInt(time.Now().UnixNano(), 36)
	body["type"] = 0
	body["content"] = content()
	st := time.Now()
	_, err := doJSON("POST", path, token, body)
	httpHist.Add(time.Since(st))
	if err != nil {
		atomic.AddInt64(&cSendFail, 1)
		noteErr("send: " + err.Error())
		return
	}
	atomic.AddInt64(&cSendOK, 1)
}

// ---------- reporting ----------
func reporter(stop chan struct{}) {
	t := time.NewTicker(5 * time.Second)
	var ls, lr, lg int64
	for {
		select {
		case <-stop:
			return
		case <-t.C:
			s, r, g := atomic.LoadInt64(&cSendOK), atomic.LoadInt64(&cRecvPrivate), atomic.LoadInt64(&cRecvGroup)
			log.Printf("conn=%d fail=%d closed=%d | send=%d (%.0f/s) sendFail=%d | recvP=%d (%.0f/s) recvG=%d (%.0f/s) ack=%d",
				atomic.LoadInt64(&cConnOK), atomic.LoadInt64(&cConnFail), atomic.LoadInt64(&cConnClosed),
				s, float64(s-ls)/5, atomic.LoadInt64(&cSendFail), r, float64(r-lr)/5, g, float64(g-lg)/5, atomic.LoadInt64(&cAckSent))
			ls, lr, lg = s, r, g
		}
	}
}

func drain(expected func() int64, got func() int64) time.Duration {
	st := time.Now()
	last := got()
	lastChange := time.Now()
	for got() < expected() {
		time.Sleep(200 * time.Millisecond)
		if g := got(); g != last {
			last, lastChange = g, time.Now()
		}
		if time.Since(lastChange) > *drainWait {
			break
		}
	}
	return time.Since(st)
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
	res := map[string]any{
		"time": time.Now().Format(time.RFC3339), "mode": *mode, "label": *label, "args": os.Args[1:],
		"conn_ok": cConnOK, "conn_fail": cConnFail, "conn_closed": cConnClosed,
		"send_ok": cSendOK, "send_fail": cSendFail, "recv_private": cRecvPrivate, "recv_group": cRecvGroup,
		"ack_sent": cAckSent, "expected": cExpected,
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
	// ring: user i (0-based within ring) is friend with i±1..i±friends/2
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
	log.SetFlags(log.Ltime | log.Lmicroseconds)
	stop := make(chan struct{})
	go reporter(stop)
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGINT, syscall.SIGTERM)

	switch *mode {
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
		summary(map[string]any{"connect_seconds": elapsed.Seconds(), "connect_rate": float64(cConnOK) / elapsed.Seconds(),
			"alive_at_end": cConnOK - atomic.LoadInt64(&cConnClosed), "hold_seconds": hold.Seconds()})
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
						send("/message/private/send", c.token, map[string]any{"recvId": f})
					}
				}
			}(uid, c)
		}
		wg.Wait()
		sendElapsed := time.Since(st)
		d := drain(func() int64 { return atomic.LoadInt64(&cSendOK) }, func() int64 { return atomic.LoadInt64(&cRecvPrivate) })
		time.Sleep(time.Second)
		shuttingDown.Store(true)
		total := time.Since(st)
		summary(map[string]any{"send_seconds": sendElapsed.Seconds(), "send_qps": float64(cSendOK) / sendElapsed.Seconds(),
			"total_seconds": total.Seconds(), "drain_seconds": d.Seconds(),
			"deliver_rate": float64(cRecvPrivate) / total.Seconds(),
			"loss": cSendOK - cRecvPrivate})
	case "group":
		raw, err := os.ReadFile(*groupFile)
		if err != nil {
			log.Fatal(err)
		}
		var all []groupDef
		json.Unmarshal(raw, &all)
		var gs []groupDef
		need := map[int64]bool{}
		for _, g := range all {
			if len(g.Members) == *groupSize {
				gs = append(gs, g)
				for _, m := range g.Members {
					need[m] = true
				}
			}
		}
		if len(gs) == 0 {
			log.Fatalf("no groups of size %d", *groupSize)
		}
		var lo, hi int64 = 1 << 62, 0
		for m := range need {
			if m < lo {
				lo = m
			}
			if m > hi {
				hi = m
			}
		}
		log.Printf("%d groups of size %d, members %d..%d", len(gs), *groupSize, lo, hi)
		clients := connectAll(lo, hi)
		startHeartbeat(clients)
		time.Sleep(2 * time.Second)
		paceStart = time.Now()
		st := time.Now()
		var wg sync.WaitGroup
		for _, g := range gs {
			for s := 0; s < *senders && s < len(g.Members); s++ {
				c := clients[g.Members[s]]
				if c == nil {
					continue
				}
				wg.Add(1)
				go func(gid int64, c *Client, fan int64) {
					defer wg.Done()
					for r := 0; r < *rounds; r++ {
						pace()
						before := atomic.LoadInt64(&cSendOK)
						send("/message/group/send", c.token, map[string]any{"groupId": gid})
						if atomic.LoadInt64(&cSendOK) > before {
							atomic.AddInt64(&cExpected, fan)
						}
					}
				}(g.Id, c, int64(len(g.Members)-1))
			}
		}
		wg.Wait()
		sendElapsed := time.Since(st)
		d := drain(func() int64 { return atomic.LoadInt64(&cExpected) }, func() int64 { return atomic.LoadInt64(&cRecvGroup) })
		total := time.Since(st)
		shuttingDown.Store(true)
		summary(map[string]any{"group_size": *groupSize, "groups": len(gs), "send_seconds": sendElapsed.Seconds(),
			"send_qps": float64(cSendOK) / sendElapsed.Seconds(), "total_seconds": total.Seconds(), "drain_seconds": d.Seconds(),
			"push_rate": float64(cRecvGroup) / total.Seconds(), "loss": cExpected - cRecvGroup})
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
						_, err = doJSON("POST", "/login", "", map[string]any{"terminal": 0, "userName": fmt.Sprintf("u%d", uid), "password": *password})
					} else {
						_, err = doJSON("GET", "/message/private/loadOfflineMessage?minId=0", mintToken(uid), nil)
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
		urls := strings.Split(*wsList, ",")
		clients := connectAll(*from, *to)
		for _, c := range clients {
			c.allURLs = urls
			c.autoReconnect = true
		}
		startHeartbeat(clients)
		time.Sleep(2 * time.Second)
		log.Printf("drain mode ready: %d clients across %d ws endpoints, sending for %v (send SIGTERM to one im-server now)",
			len(clients), len(urls), *dur)
		paceStart = time.Now()
		st := time.Now()
		deadline := st.Add(*dur)
		var wg sync.WaitGroup
		for uid, c := range clients {
			wg.Add(1)
			go func(uid int64, c *Client) {
				defer wg.Done()
				fs := friendsOf(uid)
				if len(fs) == 0 {
					return
				}
				idx := 0
				for time.Now().Before(deadline) {
					pace()
					if time.Now().After(deadline) {
						break
					}
					send("/message/private/send", c.token, map[string]any{"recvId": fs[idx%len(fs)]})
					idx++
				}
			}(uid, c)
		}
		wg.Wait()
		sendElapsed := time.Since(st)
		d := drain(func() int64 { return atomic.LoadInt64(&cSendOK) }, func() int64 { return atomic.LoadInt64(&cRecvPrivate) })
		time.Sleep(time.Second)
		shuttingDown.Store(true)
		total := time.Since(st)
		summary(map[string]any{
			"send_seconds":      sendElapsed.Seconds(),
			"send_qps":          float64(cSendOK) / sendElapsed.Seconds(),
			"total_seconds":     total.Seconds(),
			"drain_seconds":     d.Seconds(),
			"deliver_rate":      float64(cRecvPrivate) / total.Seconds(),
			"loss":              cSendOK - cRecvPrivate,
			"reconnect_signals": atomic.LoadInt64(&cReconnectSignals),
			"reconnect_ok":      atomic.LoadInt64(&cReconnectOK),
			"reconnect_fail":    atomic.LoadInt64(&cReconnectFail),
			"reconnect_latency": reconnectHist.Snapshot(),
		})
	}
	close(stop)
}
