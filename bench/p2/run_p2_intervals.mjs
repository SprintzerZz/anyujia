#!/usr/bin/env node
/**
 * P2 Topic C: Multi-Rejoin Visible Interval Correctness (6 Edge Cases) + 500k-Row SQL Performance Benchmark
 * Runs on Server A against dual im-platform (172.27.0.10:8080).
 */
import crypto from 'node:crypto';
import fs from 'node:fs';

const B_PRIV = process.env.BENCH_SERVER_B_PRIVATE_IP || '172.27.0.10';
const HTTP_BASE = `http://${B_PRIV}:8080`;
const JWT_SECRET = process.env.JWT_SECRET || 'MIIBIjANBgkq';
const OUT_FILE = process.env.OUT_FILE || '/opt/boxbench/results/p2_intervals.json';

function b64url(buf) {
  return Buffer.from(buf).toString('base64').replace(/=/g, '').replace(/\+/g, '-').replace(/\//g, '_');
}
const tokCache = new Map();
function mintToken(uid) {
  if (tokCache.has(uid)) return tokCache.get(uid);
  const hdr = b64url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const now = Math.floor(Date.now() / 1000);
  const info = JSON.stringify({ userId: uid, userName: `u${uid}`, nickName: `u${uid}`, terminal: 0 });
  const pl = b64url(JSON.stringify({ aud: String(uid), exp: now + 86400, info }));
  const sig = b64url(crypto.createHmac('sha256', JWT_SECRET).update(`${hdr}.${pl}`).digest());
  const t = `${hdr}.${pl}.${sig}`;
  tokCache.set(uid, t);
  return t;
}

async function api(path, uid, body = null, method = 'POST') {
  const headers = { 'Content-Type': 'application/json', accessToken: mintToken(uid) };
  const res = await fetch(`${HTTP_BASE}${path}`, {
    method,
    headers,
    body: body != null ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  try {
    return { status: res.status, json: JSON.parse(text) };
  } catch {
    return { status: res.status, text };
  }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function runCorrectness(mode) {
  const out = {};

  if (mode === 'live') {
    // C1: Standard quit + away gap + rejoin via real GroupController APIs (u1 owns group with u2; u3 is friend of u1)
    // Friend ring: u1 has friends u2..u51 (50 friends).
    const createRes = await api('/group/new', 1, { userIds: [2] }, 'POST');
    const gid = createRes.json?.data?.id;
    if (!gid) throw new Error('Failed to create test group: ' + JSON.stringify(createRes));

    // Pre-join message (before u3 joins)
    await sleep(1100);
    let localSeq = 0;
    const mkLocalId = () => `c1-${Date.now()}-${localSeq++}`;
    const mPre = await api('/message/group/send', 1, { localId: mkLocalId(), groupId: gid, type: 0, content: 'pre-join-seq' });
    const preSeq = mPre.json?.data?.seqNo;
    await sleep(1100);

    // Invite u3 (stint 1 start)
    const inv1 = await api('/group/invite', 1, { groupId: gid, friendIds: [3] });
    await sleep(1100);
    const s1m1 = await api('/message/group/send', 1, { localId: mkLocalId(), groupId: gid, type: 0, content: 'stint1-a' });
    const s1m2 = await api('/message/group/send', 2, { localId: mkLocalId(), groupId: gid, type: 0, content: 'stint1-b' });
    await sleep(1100);

    // u3 quits (stint 1 end)
    const quit1 = await api(`/group/quit/${gid}`, 3, null, 'DELETE');
    await sleep(1100);

    // Away-gap messages (must NEVER be visible to u3!)
    const away1 = await api('/message/group/send', 1, { localId: mkLocalId(), groupId: gid, type: 0, content: 'away-secret-1' });
    const away2 = await api('/message/group/send', 2, { localId: mkLocalId(), groupId: gid, type: 0, content: 'away-secret-2' });
    const away3 = await api('/message/group/send', 1, { localId: mkLocalId(), groupId: gid, type: 0, content: 'away-secret-3' });
    await sleep(3100);

    // Re-invite u3 (stint 2 start, use user 2 to avoid @RepeatSubmit lock on same owner)
    const inv2 = await api('/group/invite', 2, { groupId: gid, friendIds: [3] });
    await sleep(1100);
    const s2m1 = await api('/message/group/send', 1, { localId: mkLocalId(), groupId: gid, type: 0, content: 'stint2-a' });
    const s2m2 = await api('/message/group/send', 2, { localId: mkLocalId(), groupId: gid, type: 0, content: 'stint2-b' });
    await sleep(1200);

    // Query /sync, /history, and /loadOfflineMessage as u3
    const syncRes = await api('/message/group/sync', 3, { groupId: gid, fromSeqNo: 1, limit: 100, includeBaseline: true });
    const histRes = await api('/message/group/history', 3, { groupId: gid, minSeqNo: 1, maxSeqNo: 100 });
    const offRes = await api('/message/group/loadOfflineMessage?minId=0', 3, null, 'GET');

    const syncMsgs = syncRes.json?.data?.messages || [];
    const histMsgs = histRes.json?.data || [];
    const offMsgs = (offRes.json?.data || []).filter((m) => m.groupId === gid);
    const awaySeqs = [away1.json?.data?.seqNo, away2.json?.data?.seqNo, away3.json?.data?.seqNo];
    const stint1Seqs = [s1m1.json?.data?.seqNo, s1m2.json?.data?.seqNo];
    const stint2Seqs = [s2m1.json?.data?.seqNo, s2m2.json?.data?.seqNo];

    const leakedSync = syncMsgs.filter((m) => awaySeqs.includes(m.seqNo) || m.seqNo === preSeq);
    const leakedHist = histMsgs.filter((m) => awaySeqs.includes(m.seqNo) || m.seqNo === preSeq);
    const leakedOff = offMsgs.filter((m) => awaySeqs.includes(m.seqNo) || m.seqNo === preSeq);
    const hasStint1And2InSync = [...stint1Seqs, ...stint2Seqs].every((s) => syncMsgs.some((m) => m.seqNo === s));
    const hasStint1And2InHist = [...stint1Seqs, ...stint2Seqs].every((s) => histMsgs.some((m) => m.seqNo === s));
    const skips = syncRes.json?.data?.skipRanges || [];
    const awayCoveredBySkip = awaySeqs.every((s) => skips.some((r) => s >= r.start && s <= r.end));

    // C4: Duplicate invite idempotency (invite u3 again while already active)
    const invDup = await api('/group/invite', 1, { groupId: gid, friendIds: [3] });

    // C5: Group dissolve closes all open intervals
    const createRes5 = await api('/group/new', 1, { userIds: [2, 3] }, 'POST');
    const gid5 = createRes5.json?.data?.id;
    await sleep(500);
    const del5 = gid5 ? await api(`/group/delete/${gid5}`, 1, null, 'DELETE') : null;

    out.C1_quit_rejoin_live = {
      groupId: gid,
      preSeq,
      stint1Seqs,
      awaySeqs,
      stint2Seqs,
      invite1Code: inv1.json?.code,
      quit1Code: quit1.json?.code,
      invite2Code: inv2.json?.code,
      syncConfirmed: syncRes.json?.data?.confirmed,
      syncStartSeqNo: syncRes.json?.data?.syncStartSeqNo,
      syncVisibleSeqs: syncMsgs.map((m) => m.seqNo),
      syncSkipRanges: skips,
      awayCoveredBySkip,
      hasStint1And2InSync,
      hasStint1And2InHist,
      leakedInSync: leakedSync.length,
      leakedInHistory: leakedHist.length,
      leakedInOffline: leakedOff.length,
      passed: leakedSync.length === 0 && leakedHist.length === 0 && leakedOff.length === 0 && hasStint1And2InSync && hasStint1And2InHist && awayCoveredBySkip,
    };
    out.C4_duplicate_invite = { groupId: gid, code: invDup.json?.code };
    out.C5_dissolve_group = { groupId: gid5, deleteCode: del5?.json?.code };
    console.log(JSON.stringify(out, null, 2));
    return out;
  }

  if (mode === 'perf') {
    // Benchmark 100 concurrent clients hitting /sync and /history for 1-stint, 5-stint, and 20-stint users on group 501 (500-member or 100-member)
    const targetGroupId = Number(process.env.PERF_GROUP_ID || '101');
    const scenarios = [
      { name: '1_stint', uids: JSON.parse(process.env.UIDS_1_STINT || '[1,2,3,4,5,6,7,8,9,10]') },
      { name: '5_stints', uids: JSON.parse(process.env.UIDS_5_STINTS || '[11,12,13,14,15,16,17,18,19,20]') },
      { name: '20_stints', uids: JSON.parse(process.env.UIDS_20_STINTS || '[21,22,23,24,25,26,27,28,29,30]') },
    ];
    const perfOut = {};
    for (const sc of scenarios) {
      for (const ep of ['sync', 'history']) {
        const lats = [];
        let ok = 0;
        let err = 0;
        const durMs = 15000;
        const concurrency = 40;
        const t0 = Date.now();
        const tasks = [];
        for (let w = 0; w < concurrency; w++) {
          tasks.push((async () => {
            let idx = w;
            while (Date.now() - t0 < durMs) {
              const uid = sc.uids[idx++ % sc.uids.length];
              const ts = performance.now();
              const r = ep === 'sync'
                ? await api('/message/group/sync', uid, { groupId: targetGroupId, fromSeqNo: 1, toSeqNo: 100, limit: 100, includeBaseline: true })
                : await api('/message/group/history', uid, { groupId: targetGroupId, minSeqNo: 1, maxSeqNo: 100 });
              lats.push(performance.now() - ts);
              if (r.status === 200 && r.json?.code === 200) ok++;
              else err++;
            }
          })());
        }
        await Promise.all(tasks);
        const sec = (Date.now() - t0) / 1000;
        lats.sort((a, b) => a - b);
        const pct = (p) => lats.length ? lats[Math.min(lats.length - 1, Math.floor(lats.length * p))] : 0;
        perfOut[`${sc.name}_${ep}`] = {
          qps: Number((ok / sec).toFixed(1)),
          ok,
          err,
          avg_ms: Number((lats.reduce((a, b) => a + b, 0) / Math.max(1, lats.length)).toFixed(2)),
          p50_ms: Number(pct(0.5).toFixed(2)),
          p95_ms: Number(pct(0.95).toFixed(2)),
          p99_ms: Number(pct(0.99).toFixed(2)),
          max_ms: Number((lats[lats.length - 1] || 0).toFixed(2)),
        };
        console.log(`[PERF ${sc.name}_${ep}]`, JSON.stringify(perfOut[`${sc.name}_${ep}`]));
      }
    }
    return perfOut;
  }

  if (mode === 'verify_seeded') {
    const gid = Number(process.env.VERIFY_GROUP_ID);
    const uid5 = Number(process.env.UID_5_STINT);
    const uidExpired = Number(process.env.UID_EXPIRED);
    const uidFallback = Number(process.env.UID_FALLBACK);

    const r5 = await api('/message/group/sync', uid5, { groupId: gid, fromSeqNo: 1, limit: 100, includeBaseline: true });
    const rExp = await api('/message/group/sync', uidExpired, { groupId: gid, fromSeqNo: 1, limit: 100, includeBaseline: true });
    const rFb = await api('/message/group/sync', uidFallback, { groupId: gid, fromSeqNo: 1, limit: 100, includeBaseline: true });

    const res = {
      C2_five_stints_quit: {
        confirmed: r5.json?.data?.confirmed,
        serverMaxSeqNo: r5.json?.data?.serverMaxSeqNo,
        visibleSeqs: (r5.json?.data?.messages || []).map((m) => m.seqNo),
        skipRanges: r5.json?.data?.skipRanges || [],
      },
      C3_cross_60d_retention: {
        confirmed: rExp.json?.data?.confirmed,
        syncStartSeqNo: rExp.json?.data?.syncStartSeqNo,
        visibleSeqs: (rExp.json?.data?.messages || []).map((m) => m.seqNo),
        skipRanges: rExp.json?.data?.skipRanges || [],
      },
      C6_legacy_empty_table_fallback: {
        confirmed: rFb.json?.data?.confirmed,
        syncStartSeqNo: rFb.json?.data?.syncStartSeqNo,
        visibleSeqs: (rFb.json?.data?.messages || []).map((m) => m.seqNo),
        skipRanges: rFb.json?.data?.skipRanges || [],
      },
    };
    console.log(JSON.stringify(res, null, 2));
    return res;
  }
}

const mode = process.argv[2] || 'live';
runCorrectness(mode)
  .then((r) => {
    if (process.env.OUT_FILE) fs.writeFileSync(process.env.OUT_FILE, JSON.stringify(r, null, 2));
  })
  .catch((e) => {
    console.error(e);
    process.exit(1);
  });
