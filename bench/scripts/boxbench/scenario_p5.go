package main

import (
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"net"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

var (
	p5Case        = flag.String("p5-case", "dual-cross", "p5: dual-same|dual-cross|offline|ack-delay|ack-drop|read|history|dual-load|offline-load|history-conc|login-pull")
	p5User        = flag.Int64("p5-user", 901, "p5: first account in a seeded friend pair")
	p5Count       = flag.Int("p5-count", 20, "p5: messages sent between the pair")
	p5Gap         = flag.Duration("p5-gap", 100*time.Millisecond, "p5: interval between seed messages or reads")
	p5Settle      = flag.Duration("p5-settle", 3*time.Second, "p5: observation window after last send")
	p5Pairs       = flag.Int("p5-pairs", 50, "p5: number of friend pairs for multi-pair load cases")
	p5Cross       = flag.Bool("p5-cross", true, "p5: dual-load cross-gateway placement")
	p5OfflinePct  = flag.Int("p5-offline-pct", 50, "p5: offline-load recipient offline percent (0|50|100)")
	p5Duration    = flag.Duration("p5-dur", 30*time.Second, "p5: duration for load/conc cases")
	p5Concurrency = flag.Int("p5-conc", 10, "p5: concurrency for history-conc/login-pull cases")
)

type p5Terminal struct {
	user, terminal int64
	client         *Client
	mu             sync.Mutex
	deliveries     map[string]int
	failedAck      int
	readFailed     bool
	done           chan struct{}
}

func openP5Terminal(user, terminal int64, gateway string, ackAfter int) (*p5Terminal, error) {
	token := mintTerminalToken(user, int(terminal))
	conn, err := dialAndLogin(user, token, gateway)
	if err != nil {
		return nil, err
	}
	t := &p5Terminal{
		user: user, terminal: terminal, client: &Client{uid: user, token: token, conn: conn},
		deliveries: make(map[string]int), done: make(chan struct{}),
	}
	go func() {
		ticker := time.NewTicker(4 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				_ = t.client.write([]byte(`{"cmd":1,"data":{}}`))
			case <-t.done:
				return
			}
		}
	}()
	go func() {
		for {
			_, data, err := conn.ReadMessage()
			if err != nil {
				t.mu.Lock()
				t.readFailed = !errors.Is(err, net.ErrClosed)
				t.mu.Unlock()
				return
			}
			var frame inMsg
			var message msgData
			if json.Unmarshal(data, &frame) != nil || frame.Cmd != 3 ||
				json.Unmarshal(frame.Data, &message) != nil {
				continue
			}
			id, err := message.Id.Int64()
			if err != nil || id <= 0 {
				continue
			}
			t.mu.Lock()
			key := message.Id.String()
			t.deliveries[key]++
			shouldAck := ackAfter > 0 && t.deliveries[key] >= ackAfter
			t.mu.Unlock()
			if shouldAck {
				ack, _ := json.Marshal(map[string]any{"cmd": 7, "data": map[string]any{"ids": []int64{id}}})
				if t.client.write(ack) != nil {
					t.mu.Lock()
					t.failedAck++
					t.mu.Unlock()
				}
			}
		}
	}()
	return t, nil
}

func (t *p5Terminal) stop() {
	close(t.done)
	_ = t.client.conn.Close()
}

func sendP5Message(sender, receiver int64) (msgData, error) {
	localID := "p5-" + strconv.FormatInt(time.Now().UnixNano(), 36)
	response, _, err := doJSON("POST", "/message/private/send", mintTerminalToken(sender, 0), map[string]any{
		"recvId": receiver, "type": 0, "content": makeContent('m'), "localId": localID,
	})
	if err != nil {
		return msgData{}, err
	}
	var message msgData
	if err = json.Unmarshal(response.Data, &message); err != nil {
		return msgData{}, err
	}
	if id, err := message.Id.Int64(); err != nil || id <= 0 {
		return msgData{}, fmt.Errorf("invalid response message ID %q", message.Id)
	}
	return message, nil
}

func p5DeliveryReport(t *p5Terminal, messages []msgData, minimum, maximum int) (map[string]any, bool) {
	t.mu.Lock()
	defer t.mu.Unlock()
	missing, excess, received, retried := 0, 0, 0, 0
	for _, msg := range messages {
		count := t.deliveries[msg.Id.String()]
		received += count
		if count > 1 {
			retried++
		}
		if count < minimum {
			missing++
		}
		if count > maximum {
			excess++
		}
	}
	return map[string]any{
		"user": t.user, "terminal": t.terminal, "received": received, "retried": retried,
		"below_expected": missing, "above_expected": excess, "failed_ack": t.failedAck,
		"read_failed": t.readFailed,
	}, missing == 0 && excess == 0 && t.failedAck == 0 && !t.readFailed
}

func runP5Scenario() error {
	switch *p5Case {
	case "dual-load":
		return runP5DualLoad()
	case "offline-load":
		return runP5OfflineLoad()
	case "history-conc":
		return runP5HistoryConc()
	case "login-pull":
		return runP5LoginPull()
	}
	if *p5User <= 0 || *p5Count <= 0 || *p5Gap < 0 || *p5Settle < 0 {
		return fmt.Errorf("invalid p5 scenario parameters")
	}
	gateways := strings.Split(*wsList, ",")
	sender, receiver := *p5User, *p5User+1
	var terminals []*p5Terminal
	defer func() {
		for _, t := range terminals {
			t.stop()
		}
	}()
	addTerminal := func(user, terminal int64, gateway string, ackAfter int) error {
		t, err := openP5Terminal(user, terminal, gateway, ackAfter)
		if err == nil {
			terminals = append(terminals, t)
		}
		return err
	}
	switch *p5Case {
	case "dual-same", "dual-cross", "ack-delay", "ack-drop":
		if len(gateways) < 2 {
			return fmt.Errorf("two gateway addresses required")
		}
		otherGateway := gateways[0]
		if *p5Case != "dual-same" {
			otherGateway = gateways[1]
		}
		for _, item := range []struct {
			user, terminal int64
			gateway        string
			ackAfter       int
		}{
			{sender, 0, gateways[0], 1}, {sender, 1, otherGateway, 1},
			{receiver, 0, gateways[0], 1}, {receiver, 1, otherGateway, map[string]int{
				"dual-same": 1, "dual-cross": 1, "ack-delay": 2, "ack-drop": 0,
			}[*p5Case]},
		} {
			if err := addTerminal(item.user, item.terminal, item.gateway, item.ackAfter); err != nil {
				return err
			}
		}
	case "offline", "read", "history":
		// HTTP seed traffic runs while the recipient has no active socket.
	default:
		return fmt.Errorf("unknown p5 scenario %q", *p5Case)
	}

	messages := make([]msgData, 0, *p5Count)
	sends := NewHist()
	for i := 0; i < *p5Count; i++ {
		start := time.Now()
		message, err := sendP5Message(sender, receiver)
		if err != nil {
			return err
		}
		sends.Add(time.Since(start))
		messages = append(messages, message)
		if i+1 < *p5Count {
			time.Sleep(*p5Gap)
		}
	}
	time.Sleep(*p5Settle)
	details, pass := map[string]any{"case": *p5Case, "messages": len(messages), "http_latency": sends.Snapshot()}, true
	if len(terminals) > 0 {
		delivery := make([]map[string]any, 0, len(terminals))
		for i, t := range terminals {
			minimum, maximum := 1, 1
			switch {
			case i == 0:
				minimum, maximum = 0, 0
			case i == 3 && *p5Case == "ack-delay":
				minimum, maximum = 2, 2
			case i == 3 && *p5Case == "ack-drop":
				minimum, maximum = 3, 3
			}
			stats, ok := p5DeliveryReport(t, messages, minimum, maximum)
			delivery = append(delivery, stats)
			pass = pass && ok
		}
		details["deliveries"] = delivery
	} else {
		endpointResult, err := runP5QueryScenario(sender, receiver, messages)
		if err != nil {
			return err
		}
		details["query"] = endpointResult
	}
	details["passed"] = pass
	result, err := json.Marshal(details)
	if err != nil {
		return err
	}
	fmt.Println(string(result))
	if !pass {
		return fmt.Errorf("terminal delivery count did not match expectations")
	}
	return nil
}

func runP5QueryScenario(sender, receiver int64, messages []msgData) (map[string]any, error) {
	token := mintTerminalToken(receiver, 0)
	matched := make(map[string]int)
	start := time.Now()
	switch *p5Case {
	case "offline":
		firstID, _ := messages[0].Id.Int64()
		response, _, err := doJSON("GET", fmt.Sprintf("/message/private/loadOfflineMessage?minId=%d", firstID-1), token, nil)
		if err != nil {
			return nil, err
		}
		var rows []msgData
		if err := json.Unmarshal(response.Data, &rows); err != nil {
			return nil, err
		}
		for _, row := range rows {
			matched[row.Id.String()]++
		}
	case "history":
		seqs := make([]int64, 0, len(messages))
		for _, row := range messages {
			seq, err := row.SeqNo.Int64()
			if err != nil {
				return nil, err
			}
			seqs = append(seqs, seq)
		}
		response, _, err := doJSON("POST", "/message/private/history", token, map[string]any{"friendId": sender, "seqNos": seqs})
		if err != nil {
			return nil, err
		}
		var rows []msgData
		if err := json.Unmarshal(response.Data, &rows); err != nil {
			return nil, err
		}
		for _, row := range rows {
			matched[row.Id.String()]++
		}
	case "read":
		latency := NewHist()
		for _, row := range messages {
			t := time.Now()
			query := fmt.Sprintf("/message/private/readed?friendId=%d&messageId=%s", sender, row.Id.String())
			if _, _, err := doJSON("PUT", query, token, nil); err != nil {
				return nil, err
			}
			latency.Add(time.Since(t))
			time.Sleep(*p5Gap)
		}
		time.Sleep(250 * time.Millisecond)
		r, _, err := doJSON("GET", fmt.Sprintf("/message/private/maxReadedId?friendId=%d", receiver), mintTerminalToken(sender, 0), nil)
		if err != nil {
			return nil, err
		}
		var maxRead json.Number
		if err := json.Unmarshal(r.Data, &maxRead); err != nil {
			return nil, err
		}
		if maxRead != messages[len(messages)-1].Id {
			return nil, fmt.Errorf("final read position %s differs from last sent ID %s", maxRead, messages[len(messages)-1].Id)
		}
		return map[string]any{"final_read_id": maxRead, "latency": latency.Snapshot()}, nil
	}
	for _, message := range messages {
		if count := matched[message.Id.String()]; count != 1 {
			return nil, fmt.Errorf("query returned message %s %d times", message.Id, count)
		}
	}
	return map[string]any{"matched": len(messages), "duration_ms": float64(time.Since(start).Microseconds()) / 1000}, nil
}

// runP5DualLoad benchmarks B02: N pairs each with 4 terminals (sender T0/T1, receiver T0/T1),
// placed on same gateway or across two gateways, sending at target -qps for -p5-dur.
func runP5DualLoad() error {
	gateways := strings.Split(*wsList, ",")
	if len(gateways) < 2 {
		return fmt.Errorf("two gateway addresses required")
	}
	otherGw := gateways[0]
	if *p5Cross {
		otherGw = gateways[1]
	}
	type pair struct {
		sender, receiver int64
		terms            [4]*p5Terminal // s0, s1, r0, r1
		sent             []msgData
		mu               sync.Mutex
	}
	pairs := make([]*pair, 0, *p5Pairs)
	defer func() {
		for _, p := range pairs {
			for _, t := range p.terms {
				if t != nil {
					t.stop()
				}
			}
		}
	}()
	for i := 0; i < *p5Pairs; i++ {
		s := *p5User + int64(i*2)
		r := s + 1
		p := &pair{sender: s, receiver: r}
		var err error
		if p.terms[0], err = openP5Terminal(s, 0, gateways[0], 1); err != nil {
			return fmt.Errorf("open s0 %d: %w", s, err)
		}
		if p.terms[1], err = openP5Terminal(s, 1, otherGw, 1); err != nil {
			return fmt.Errorf("open s1 %d: %w", s, err)
		}
		if p.terms[2], err = openP5Terminal(r, 0, gateways[0], 1); err != nil {
			return fmt.Errorf("open r0 %d: %w", r, err)
		}
		if p.terms[3], err = openP5Terminal(r, 1, otherGw, 1); err != nil {
			return fmt.Errorf("open r1 %d: %w", r, err)
		}
		pairs = append(pairs, p)
	}
	time.Sleep(1 * time.Second)
	paceStart = time.Now()
	atomic.StoreInt64(&paceN, 0)
	st := time.Now()
	deadline := st.Add(*p5Duration)
	hist := NewHist()
	var failCnt int64
	var wg sync.WaitGroup
	for _, p := range pairs {
		wg.Add(1)
		go func(p *pair) {
			defer wg.Done()
			for time.Now().Before(deadline) {
				if !paceBefore(deadline) {
					break
				}
				t0 := time.Now()
				msg, err := sendP5Message(p.sender, p.receiver)
				hist.Add(time.Since(t0))
				if err != nil {
					atomic.AddInt64(&failCnt, 1)
					continue
				}
				p.mu.Lock()
				p.sent = append(p.sent, msg)
				p.mu.Unlock()
			}
		}(p)
	}
	wg.Wait()
	elapsed := time.Since(st)
	time.Sleep(*p5Settle)

	var totalSent, s0Recv, s1Recv, r0Recv, r1Recv, missing, excess int
	for _, p := range pairs {
		totalSent += len(p.sent)
		for idx, t := range p.terms {
			minExp, maxExp := 1, 1
			if idx == 0 {
				minExp, maxExp = 0, 0
			}
			rep, _ := p5DeliveryReport(t, p.sent, minExp, maxExp)
			missing += rep["below_expected"].(int)
			excess += rep["above_expected"].(int)
			rec := rep["received"].(int)
			switch idx {
			case 0:
				s0Recv += rec
			case 1:
				s1Recv += rec
			case 2:
				r0Recv += rec
			case 3:
				r1Recv += rec
			}
		}
	}
	out := map[string]any{
		"case":         "dual-load",
		"cross":        *p5Cross,
		"pairs":        *p5Pairs,
		"send_seconds": elapsed.Seconds(),
		"send_ok":      totalSent,
		"send_fail":    failCnt,
		"send_qps":     float64(totalSent) / elapsed.Seconds(),
		"http_latency": hist.Snapshot(),
		"s0_recv":      s0Recv,
		"s1_recv":      s1Recv,
		"r0_recv":      r0Recv,
		"r1_recv":      r1Recv,
		"missing":      missing,
		"excess":       excess,
		"passed":       failCnt == 0 && missing == 0 && excess == 0,
	}
	b, _ := json.Marshal(out)
	fmt.Println(string(b))
	if failCnt > 0 || missing > 0 || excess > 0 {
		return fmt.Errorf("dual-load check failed: fail=%d missing=%d excess=%d", failCnt, missing, excess)
	}
	return nil
}

// runP5OfflineLoad benchmarks B03: N pairs with sender always online, receiver offline according to p5OfflinePct (0/50/100).
// After sending for p5Duration, offline receivers pull /loadOfflineMessage and verify 100% delivery.
func runP5OfflineLoad() error {
	gateways := strings.Split(*wsList, ",")
	type pair struct {
		sender, receiver int64
		recvOnline       bool
		sTerm, rTerm     *p5Terminal
		sent             []msgData
		mu               sync.Mutex
	}
	pairs := make([]*pair, 0, *p5Pairs)
	defer func() {
		for _, p := range pairs {
			if p.sTerm != nil {
				p.sTerm.stop()
			}
			if p.rTerm != nil {
				p.rTerm.stop()
			}
		}
	}()
	offlinePairs := (*p5Pairs * *p5OfflinePct) / 100
	for i := 0; i < *p5Pairs; i++ {
		s := *p5User + int64(i*2)
		r := s + 1
		online := i >= offlinePairs
		p := &pair{sender: s, receiver: r, recvOnline: online}
		var err error
		if p.sTerm, err = openP5Terminal(s, 0, gateways[i%len(gateways)], 1); err != nil {
			return fmt.Errorf("open sender %d: %w", s, err)
		}
		if online {
			if p.rTerm, err = openP5Terminal(r, 0, gateways[(i+1)%len(gateways)], 1); err != nil {
				return fmt.Errorf("open receiver %d: %w", r, err)
			}
		}
		pairs = append(pairs, p)
	}
	time.Sleep(1 * time.Second)
	paceStart = time.Now()
	atomic.StoreInt64(&paceN, 0)
	st := time.Now()
	deadline := st.Add(*p5Duration)
	hist := NewHist()
	var failCnt int64
	var wg sync.WaitGroup
	for _, p := range pairs {
		wg.Add(1)
		go func(p *pair) {
			defer wg.Done()
			for time.Now().Before(deadline) {
				if !paceBefore(deadline) {
					break
				}
				t0 := time.Now()
				msg, err := sendP5Message(p.sender, p.receiver)
				hist.Add(time.Since(t0))
				if err != nil {
					atomic.AddInt64(&failCnt, 1)
					continue
				}
				p.mu.Lock()
				p.sent = append(p.sent, msg)
				p.mu.Unlock()
			}
		}(p)
	}
	wg.Wait()
	elapsed := time.Since(st)
	time.Sleep(*p5Settle)

	var onlineSent, onlineMissing, onlineExcess, offlineSent, offlinePulled, offlineMissing int
	pullHist := NewHist()
	for _, p := range pairs {
		if p.recvOnline {
			onlineSent += len(p.sent)
			rep, _ := p5DeliveryReport(p.rTerm, p.sent, 1, 1)
			onlineMissing += rep["below_expected"].(int)
			onlineExcess += rep["above_expected"].(int)
		} else {
			offlineSent += len(p.sent)
			if len(p.sent) == 0 {
				continue
			}
			firstID, _ := p.sent[0].Id.Int64()
			token := mintTerminalToken(p.receiver, 0)
			t0 := time.Now()
			resp, _, err := doJSON("GET", fmt.Sprintf("/message/private/loadOfflineMessage?minId=%d", firstID-1), token, nil)
			pullHist.Add(time.Since(t0))
			if err != nil {
				offlineMissing += len(p.sent)
				continue
			}
			var rows []msgData
			_ = json.Unmarshal(resp.Data, &rows)
			seen := make(map[string]int, len(rows))
			for _, row := range rows {
				seen[row.Id.String()]++
			}
			for _, msg := range p.sent {
				if seen[msg.Id.String()] >= 1 {
					offlinePulled++
				} else {
					offlineMissing++
				}
			}
		}
	}
	totalSent := onlineSent + offlineSent
	out := map[string]any{
		"case":            "offline-load",
		"offline_pct":     *p5OfflinePct,
		"pairs":           *p5Pairs,
		"send_seconds":    elapsed.Seconds(),
		"send_ok":         totalSent,
		"send_fail":       failCnt,
		"send_qps":        float64(totalSent) / elapsed.Seconds(),
		"http_latency":    hist.Snapshot(),
		"pull_latency":    pullHist.Snapshot(),
		"online_sent":     onlineSent,
		"online_missing":  onlineMissing,
		"online_excess":   onlineExcess,
		"offline_sent":    offlineSent,
		"offline_pulled":  offlinePulled,
		"offline_missing": offlineMissing,
		"passed":          failCnt == 0 && onlineMissing == 0 && onlineExcess == 0 && offlineMissing == 0,
	}
	b, _ := json.Marshal(out)
	fmt.Println(string(b))
	if failCnt > 0 || onlineMissing > 0 || onlineExcess > 0 || offlineMissing > 0 {
		return fmt.Errorf("offline-load check failed")
	}
	return nil
}

// runP5HistoryConc benchmarks B07: concurrent /message/private/history queries at p5Concurrency for p5Duration.
func runP5HistoryConc() error {
	sender, receiver := *p5User, *p5User+1
	messages := make([]msgData, 0, *p5Count)
	seqs := make([]int64, 0, *p5Count)
	for i := 0; i < *p5Count; i++ {
		msg, err := sendP5Message(sender, receiver)
		if err != nil {
			return fmt.Errorf("seed history msg %d: %w", i, err)
		}
		seq, err := msg.SeqNo.Int64()
		if err != nil {
			return err
		}
		messages = append(messages, msg)
		seqs = append(seqs, seq)
	}
	time.Sleep(*p5Settle)
	token := mintTerminalToken(receiver, 0)
	hist := NewHist()
	st := time.Now()
	deadline := st.Add(*p5Duration)
	var okCnt, failCnt, mismatchCnt int64
	var mu sync.Mutex
	var wg sync.WaitGroup
	for w := 0; w < *p5Concurrency; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for time.Now().Before(deadline) {
				t0 := time.Now()
				resp, _, err := doJSON("POST", "/message/private/history", token, map[string]any{"friendId": sender, "seqNos": seqs})
				hist.Add(time.Since(t0))
				if err != nil {
					mu.Lock()
					failCnt++
					mu.Unlock()
					continue
				}
				var rows []msgData
				if json.Unmarshal(resp.Data, &rows) != nil || len(rows) != len(messages) {
					mu.Lock()
					mismatchCnt++
					mu.Unlock()
					continue
				}
				mu.Lock()
				okCnt++
				mu.Unlock()
			}
		}()
	}
	wg.Wait()
	elapsed := time.Since(st)
	out := map[string]any{
		"case":          "history-conc",
		"concurrency":   *p5Concurrency,
		"page_size":     len(messages),
		"seconds":       elapsed.Seconds(),
		"query_ok":      okCnt,
		"query_fail":    failCnt,
		"row_mismatch":  mismatchCnt,
		"qps":           float64(okCnt) / elapsed.Seconds(),
		"query_latency": hist.Snapshot(),
		"passed":        failCnt == 0 && mismatchCnt == 0 && okCnt > 0,
	}
	b, _ := json.Marshal(out)
	fmt.Println(string(b))
	if failCnt > 0 || mismatchCnt > 0 {
		return fmt.Errorf("history-conc failed: fail=%d mismatch=%d", failCnt, mismatchCnt)
	}
	return nil
}

// runP5LoginPull verifies B08 chained login -> pull with concurrent new messages arriving during pull.
func runP5LoginPull() error {
	sender, receiver := *p5User, *p5User+1
	initial := make([]msgData, 0, *p5Count)
	for i := 0; i < *p5Count; i++ {
		msg, err := sendP5Message(sender, receiver)
		if err != nil {
			return fmt.Errorf("seed initial offline msg %d: %w", i, err)
		}
		initial = append(initial, msg)
	}
	firstID, _ := initial[0].Id.Int64()
	// Start concurrent new sends while receiver logs in and pulls in two rounds
	extra := make([]msgData, 0, 20)
	var extraMu sync.Mutex
	doneSend := make(chan struct{})
	go func() {
		defer close(doneSend)
		for i := 0; i < 20; i++ {
			if msg, err := sendP5Message(sender, receiver); err == nil {
				extraMu.Lock()
				extra = append(extra, msg)
				extraMu.Unlock()
			}
			time.Sleep(15 * time.Millisecond)
		}
	}()

	tLogin := time.Now()
	loginResp, _, err := doJSON("POST", "/login", "", map[string]any{
		"terminal": 0, "userName": fmt.Sprintf("u%d", receiver), "password": *password,
	})
	loginMs := float64(time.Since(tLogin).Microseconds()) / 1000
	if err != nil {
		return fmt.Errorf("login failed: %w", err)
	}
	var loginPayload struct {
		AccessToken string `json:"accessToken"`
	}
	if err := json.Unmarshal(loginResp.Data, &loginPayload); err != nil || loginPayload.AccessToken == "" {
		return fmt.Errorf("invalid login token")
	}

	tPull1 := time.Now()
	r1, _, err := doJSON("GET", fmt.Sprintf("/message/private/loadOfflineMessage?minId=%d", firstID-1), loginPayload.AccessToken, nil)
	pull1Ms := float64(time.Since(tPull1).Microseconds()) / 1000
	if err != nil {
		return fmt.Errorf("round1 pull failed: %w", err)
	}
	var rows1 []msgData
	_ = json.Unmarshal(r1.Data, &rows1)
	maxID := firstID - 1
	seen := make(map[string]int)
	for _, row := range rows1 {
		id, _ := row.Id.Int64()
		if id > maxID {
			maxID = id
		}
		seen[row.Id.String()]++
	}
	<-doneSend
	time.Sleep(300 * time.Millisecond)
	tPull2 := time.Now()
	r2, _, err := doJSON("GET", fmt.Sprintf("/message/private/loadOfflineMessage?minId=%d", maxID), loginPayload.AccessToken, nil)
	pull2Ms := float64(time.Since(tPull2).Microseconds()) / 1000
	if err != nil {
		return fmt.Errorf("round2 pull failed: %w", err)
	}
	var rows2 []msgData
	_ = json.Unmarshal(r2.Data, &rows2)
	crossPageDup := 0
	for _, row := range rows2 {
		if seen[row.Id.String()] > 0 {
			crossPageDup++
		}
		seen[row.Id.String()]++
	}
	missingInit, missingExtra := 0, 0
	for _, m := range initial {
		if seen[m.Id.String()] < 1 {
			missingInit++
		}
	}
	for _, m := range extra {
		if seen[m.Id.String()] < 1 {
			missingExtra++
		}
	}
	out := map[string]any{
		"case":           "login-pull",
		"initial_sent":   len(initial),
		"extra_sent":     len(extra),
		"round1_rows":    len(rows1),
		"round2_rows":    len(rows2),
		"cross_page_dup": crossPageDup,
		"missing_init":   missingInit,
		"missing_extra":  missingExtra,
		"login_ms":       loginMs,
		"pull1_ms":       pull1Ms,
		"pull2_ms":       pull2Ms,
		"passed":         missingInit == 0 && missingExtra == 0 && crossPageDup == 0,
	}
	b, _ := json.Marshal(out)
	fmt.Println(string(b))
	if missingInit > 0 || missingExtra > 0 || crossPageDup > 0 {
		return fmt.Errorf("login-pull check failed: missingInit=%d missingExtra=%d dup=%d", missingInit, missingExtra, crossPageDup)
	}
	return nil
}
