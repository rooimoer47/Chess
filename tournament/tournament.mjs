#!/usr/bin/env node
// Bot tournament client. Plays every pair of server bots against each other on
// running chess servers and writes the results to an HTML report (plus the raw
// results as JSON next to it). ./tournament.sh starts the servers and runs this.
//
// The server has no bot-vs-bot mode, so each tournament game is two ordinary
// bot games run side by side: in one we play black against the white bot, in
// the other white against the black bot. Each bot's move is copied into the
// other game, so the two bots play each other using the code that runs in
// production, opening book included.
//
// Bot draw offers are ignored. The server's bots offer a draw at random (5% a
// move) and accept one on a coin toss, so passing them on would end most games
// in an agreed draw that says nothing about strength. Games still end in draws
// by stalemate, repetition, the fifty-move rule and insufficient material.
//
//   node tournament/tournament.mjs --url http://127.0.0.1:8080 [--url ...]
//        [--bots random,alan,barbara,claude] [--games 100] [--parallel 6]
//        [--out tournament-results/tournament.html]
//   node tournament/tournament.mjs --from-json results.json --out report.html
//        rebuilds a report from the results of an earlier run, playing nothing

import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname } from 'node:path';
import { parseArgs } from 'node:util';
import { randomBytes } from 'node:crypto';

const { values: opts } = parseArgs({
    options: {
        url: { type: 'string', multiple: true, default: ['http://127.0.0.1:8080'] },
        bots: { type: 'string', default: 'random,alan,barbara,claude' },
        games: { type: 'string', default: '100' },
        parallel: { type: 'string', default: '6' },
        out: { type: 'string', default: 'tournament-results/tournament.html' },
        'max-plies': { type: 'string', default: '1000' },
        'move-timeout': { type: 'string', default: '300' },
        'from-json': { type: 'string' },
    },
});

const saved = opts['from-json'] ? JSON.parse(readFileSync(opts['from-json'], 'utf8')) : null;
const BOTS = saved ? saved.bots : opts.bots.split(',').map(s => s.trim().toLowerCase()).filter(Boolean);
const GAMES_PER_PAIR = saved ? saved.gamesPerPair : Number(opts.games);
const PARALLEL = Number(opts.parallel);
const MAX_PLIES = Number(opts['max-plies']);
const MOVE_TIMEOUT_MS = Number(opts['move-timeout']) * 1000;
const OUT_HTML = opts.out;
const OUT_JSON = OUT_HTML.replace(/\.html?$/i, '') + '.json';
const URLS = opts.url.map(u => u.replace(/\/+$/, ''));

const TERMINAL = new Set([
    'CHECKMATE', 'STALEMATE', 'THREEFOLD_REPETITION', 'FIFTY_MOVE_RULE',
    'INSUFFICIENT_MATERIAL', 'DRAW_AGREED', 'RESIGNED', 'TIMEOUT',
]);
const DISPLAY = { random: 'Random', alan: 'Alan', barbara: 'Barbara', claude: 'Claude' };
const display = bot => DISPLAY[bot] ?? bot;

// ---------------------------------------------------------------- server I/O

async function register(baseUrl, username) {
    const password = randomBytes(12).toString('hex');
    const res = await fetch(`${baseUrl}/api/auth/register`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username, password }),
    });
    if (!res.ok) throw new Error(`register ${username} on ${baseUrl}: HTTP ${res.status} ${await res.text()}`);
    const cookie = res.headers.getSetCookie().map(c => c.split(';')[0]).join('; ');
    if (!cookie) throw new Error(`register ${username}: no auth cookie in the response`);
    return cookie;
}

// Abandons any game of ours still open on the server. A live game would be
// reattached to by the next game against that bot instead of starting afresh.
async function abandonOpenGames(baseUrl, cookie, username) {
    const base = `${baseUrl}/api/users/${encodeURIComponent(username)}/active-games`;
    const res = await fetch(base, { headers: { Cookie: cookie } });
    if (!res.ok) throw new Error(`active games for ${username}: HTTP ${res.status}`);
    const open = await res.json();
    for (const g of open) {
        await fetch(`${base}/${g.gameId}/abandon`, { method: 'POST', headers: { Cookie: cookie } });
    }
    return open;
}

// One WebSocket to /ws/game, with its messages queued so they can be awaited in order.
class Connection {
    constructor(ws) {
        this.ws = ws;
        this.queue = [];
        this.waiter = null;
        ws.addEventListener('message', e => this.push(JSON.parse(e.data)));
        ws.addEventListener('close', () => this.push({ type: '__CLOSED' }));
    }

    static open(baseUrl, cookie, bot, color) {
        const url = `${baseUrl.replace(/^http/, 'ws')}/ws/game?bot=${encodeURIComponent(bot)}&color=${color}`;
        const ws = new WebSocket(url, { headers: { Cookie: cookie } });
        const conn = new Connection(ws);
        return new Promise((resolve, reject) => {
            ws.addEventListener('open', () => resolve(conn), { once: true });
            ws.addEventListener('error', () => reject(new Error(`could not connect to ${url}`)), { once: true });
        });
    }

    push(msg) {
        if (this.waiter) {
            const w = this.waiter;
            this.waiter = null;
            w(msg);
        } else {
            this.queue.push(msg);
        }
    }

    next(timeoutMs) {
        if (this.queue.length) return Promise.resolve(this.queue.shift());
        return new Promise((resolve, reject) => {
            const timer = setTimeout(() => {
                this.waiter = null;
                reject(new Error(`no message from the server within ${timeoutMs / 1000}s`));
            }, timeoutMs);
            this.waiter = msg => { clearTimeout(timer); resolve(msg); };
        });
    }

    // Resolves with the first message `accept` returns true for; other messages are dropped.
    async until(accept, timeoutMs = MOVE_TIMEOUT_MS) {
        const deadline = Date.now() + timeoutMs;
        for (;;) {
            const msg = await this.next(Math.max(1, deadline - Date.now()));
            if (msg.type === '__CLOSED') throw new Error('the server closed the connection');
            if (msg.type === 'ERROR') throw new Error(`server error: ${msg.message}`);
            if (msg.type === 'BOARD_UPDATE') this.board = msg;
            if (accept(msg)) return msg;
        }
    }

    send(msg) {
        if (this.ws.readyState === WebSocket.OPEN) this.ws.send(JSON.stringify(msg));
    }

    close() {
        try { this.ws.close(); } catch { /* already closed */ }
    }
}

// Opens a bot game in which we play `color`, and returns it with its first board.
async function openBotGame(baseUrl, cookie, bot, color) {
    const conn = await Connection.open(baseUrl, cookie, bot, color);
    const waiting = await conn.until(m => m.type === 'WAITING' || m.type === 'WAITING_QUEUE');
    if (waiting.color !== color) {
        conn.close();
        throw new Error(`asked to play ${color} against ${bot} but the server gave us ${waiting.color}`);
    }
    const board = await conn.until(m => m.type === 'BOARD_UPDATE');
    return { conn, board, color };
}

const sameMove = (a, b) => a && b && a.fromRow === b.fromRow && a.fromCol === b.fromCol
    && a.toRow === b.toRow && a.toCol === b.toCol;

// Plays `move` (the other bot's) as our move in `game`, and returns the next
// board on which it is our turn again (the bot replied) or the game is over.
async function relay(game, move) {
    const piece = game.conn.board.board[move.fromRow][move.fromCol];
    // Until the promotion is chosen the server's updates show the promoting side
    // still to move, and can carry a status (stalemate, say) that isn't real.
    let promotionPending = piece?.type === 'PAWN' && (move.toRow === 0 || move.toRow === 7);
    game.conn.send({ type: 'MOVE', ...move });
    return game.conn.until(m => {
        if (m.type === 'PROMOTION_NEEDED') {
            game.conn.send({ type: 'PROMOTE', choice: 'QUEEN' }); // the bots always promote to a queen
            promotionPending = false;
            return false;
        }
        if (m.type !== 'BOARD_UPDATE' || promotionPending) return false;
        if (TERMINAL.has(m.status)) return true;
        return m.currentTurn === game.color && !sameMove(m.lastMove, move);
    });
}

// Plays one game of `white` against `black`; resolves with how it went.
async function playGame(baseUrl, cookie, white, black) {
    const started = Date.now();
    const moves = [];
    let vsWhite, vsBlack;
    try {
        vsWhite = await openBotGame(baseUrl, cookie, white, 'BLACK'); // the white bot's game
        vsBlack = await openBotGame(baseUrl, cookie, black, 'WHITE'); // the black bot's game

        // The white bot opens the game.
        let board = vsWhite.board;
        if (board.currentTurn === 'WHITE' && !TERMINAL.has(board.status)) {
            board = await vsWhite.conn.until(m => m.type === 'BOARD_UPDATE'
                && (m.currentTurn === 'BLACK' || TERMINAL.has(m.status)));
        }

        // `board` has just been changed by the bot of `from`; copy that move into `to`.
        let from = vsWhite, to = vsBlack;
        for (;;) {
            const move = board.lastMove;
            moves.push(move);
            if (TERMINAL.has(board.status)) {
                // Play the final move in the other game too, so neither stays open
                // on the server (a live game would be reattached to the next time).
                const closing = await relay(to, move);
                if (closing.status !== board.status) {
                    console.warn(`  warning: games ended differently (${board.status} / ${closing.status})`);
                }
                return finish(board.status, board.currentTurn);
            }
            if (moves.length >= MAX_PLIES) {
                from.conn.send({ type: 'RESIGN' });
                to.conn.send({ type: 'RESIGN' });
                return finish('MOVE_LIMIT', null, undefined, materialBalance(board.board));
            }
            board = await relay(to, move);
            [from, to] = [to, from];
        }
    } catch (err) {
        vsWhite?.conn.send({ type: 'RESIGN' });
        vsBlack?.conn.send({ type: 'RESIGN' });
        return finish('ERROR', null, err.message);
    } finally {
        // Give the resignations a moment to arrive before hanging up.
        if (vsWhite || vsBlack) await new Promise(r => setTimeout(r, 50));
        vsWhite?.conn.close();
        vsBlack?.conn.close();
    }

    function finish(reason, sideToMove, error, material) {
        let result = '1/2-1/2';
        if (reason === 'CHECKMATE') result = sideToMove === 'WHITE' ? '0-1' : '1-0';
        if (reason === 'ERROR') result = '*';
        return {
            white, black, result, reason, plies: moves.length,
            seconds: (Date.now() - started) / 1000,
            moves: moves.map(toUci),
            ...(error ? { error } : {}),
            ...(material !== undefined ? { material } : {}),
        };
    }
}

// White's material minus Black's, in pawns.
const VALUES = { PAWN: 1, KNIGHT: 3, BISHOP: 3, ROOK: 5, QUEEN: 9, KING: 0 };
const materialBalance = board => board.flat().filter(Boolean)
    .reduce((sum, p) => sum + (p.color === 'WHITE' ? 1 : -1) * VALUES[p.type], 0);

// Row 0 is rank 1, column 0 is file a.
const toUci = m => m ? `${'abcdefgh'[m.fromCol]}${m.fromRow + 1}${'abcdefgh'[m.toCol]}${m.toRow + 1}` : '?';

// ---------------------------------------------------------------- tournament

const pairs = [];
for (let i = 0; i < BOTS.length; i++) {
    for (let j = i + 1; j < BOTS.length; j++) pairs.push([BOTS[i], BOTS[j]]);
}
// Game by game across all pairs, so a report taken midway covers every pair.
// Colours alternate, so with an even game count each bot is white in half.
const jobs = [];
for (let g = 0; g < GAMES_PER_PAIR; g++) {
    for (const [a, b] of pairs) jobs.push(g % 2 === 0 ? { white: a, black: b } : { white: b, black: a });
}
const totalJobs = jobs.length;

const runId = randomBytes(3).toString('hex');
const startedAt = new Date();
const results = [];
let interrupted = false;

async function worker(index) {
    const baseUrl = URLS[index % URLS.length];
    let account = 0;
    let username = `tourney-${runId}-${index}-${account}`;
    let cookie = await register(baseUrl, username);
    while (jobs.length && !interrupted) {
        const job = jobs.shift();
        const game = await playGame(baseUrl, cookie, job.white, job.black);
        if (interrupted) return;
        const leftOpen = await abandonOpenGames(baseUrl, cookie, username).catch(() => []);
        for (const g of leftOpen) {
            console.warn(`  note: game ${g.gameId} (${g.color} against ${g.botType}) was still open on the server; abandoned it`);
        }
        results.push(game);
        const n = String(results.length).padStart(String(totalJobs).length);
        const detail = game.error ? `ERROR: ${game.error}` : `${game.reason.toLowerCase()}, ${game.plies} plies`;
        console.log(`[${n}/${totalJobs}] ${display(game.white)} - ${display(game.black)}  `
            + `${game.result.padEnd(7)} ${detail}  (${game.seconds.toFixed(1)}s)`);
        writeReport();
        // After a failure a game may still be open on the server, and the next
        // game against that bot would be reattached to it: start afresh.
        if (game.error) {
            username = `tourney-${runId}-${index}-${++account}`;
            cookie = await register(baseUrl, username);
        }
    }
}

function writeReport() {
    const finishedAt = new Date();
    const data = {
        startedAt: startedAt.toISOString(), finishedAt: finishedAt.toISOString(),
        bots: BOTS, gamesPerPair: GAMES_PER_PAIR, servers: URLS.length, results,
    };
    mkdirSync(dirname(OUT_HTML) || '.', { recursive: true });
    writeFileSync(OUT_JSON, JSON.stringify(data, null, 1));
    writeFileSync(OUT_HTML, renderHtml(data, totalJobs - results.length));
}


// ---------------------------------------------------------------- report

function score(result, bot, game) {
    if (result === '1/2-1/2') return 0.5;
    const whiteWon = result === '1-0';
    return (game.white === bot) === whiteWon ? 1 : 0;
}

function tally(games, bot) {
    const t = { games: 0, w: 0, d: 0, l: 0, points: 0 };
    for (const g of games) {
        const s = score(g.result, bot, g);
        t.games++;
        t.points += s;
        if (s === 1) t.w++; else if (s === 0) t.l++; else t.d++;
    }
    return t;
}

function eloDiff(points, games) {
    if (!games) return '';
    const s = points / games;
    if (s >= 1) return '+∞';
    if (s <= 0) return '−∞';
    const d = Math.round(400 * Math.log10(s / (1 - s)));
    return d > 0 ? `+${d}` : d < 0 ? `−${-d}` : '0';
}

const pct = (points, games) => games ? `${(100 * points / games).toFixed(1)}%` : '–';
const fmtPoints = p => Number.isInteger(p) ? String(p) : p.toFixed(1);
const esc = s => String(s).replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
const REASONS = {
    CHECKMATE: 'Checkmate', STALEMATE: 'Stalemate', THREEFOLD_REPETITION: 'Threefold repetition',
    FIFTY_MOVE_RULE: 'Fifty-move rule', INSUFFICIENT_MATERIAL: 'Insufficient material',
    MOVE_LIMIT: `Move limit (${MAX_PLIES} plies)`, DRAW_AGREED: 'Draw agreed', ERROR: 'Error',
};

function materialNote(g) {
    if (g.material === undefined) return '';
    if (g.material === 0) return ', material level';
    return `, ${g.material > 0 ? 'White' : 'Black'} up ${Math.abs(g.material)}`;
}

// A cell tint from red (scored 0%) through neutral to green (scored 100%).
function tint(points, games) {
    if (!games) return '';
    const s = points / games;
    const hue = s >= 0.5 ? 145 : 5;
    const alpha = (Math.abs(s - 0.5) * 2 * 0.45).toFixed(3);
    return ` style="background: hsla(${hue}, 60%, 45%, ${alpha})"`;
}

function renderHtml(data, remaining) {
    const played = data.results.filter(g => g.result !== '*');
    const errors = data.results.length - played.length;
    const between = (a, b) => played.filter(g => (g.white === a && g.black === b) || (g.white === b && g.black === a));
    const involving = bot => played.filter(g => g.white === bot || g.black === bot);

    const standings = data.bots.map(bot => ({ bot, ...tally(involving(bot), bot) }))
        .sort((x, y) => y.points / (y.games || 1) - x.points / (x.games || 1) || y.points - x.points);

    const standingRows = standings.map((t, i) => `
        <tr><td class="num">${i + 1}</td><th scope="row">${esc(display(t.bot))}</th>
        <td class="num">${t.games}</td><td class="num">${t.w}</td><td class="num">${t.d}</td><td class="num">${t.l}</td>
        <td class="num strong">${fmtPoints(t.points)}</td><td class="num"${tint(t.points, t.games)}>${pct(t.points, t.games)}</td></tr>`).join('');

    const order = standings.map(t => t.bot);
    const crossHead = order.map(b => `<th scope="col">${esc(display(b))}</th>`).join('');
    const crossRows = order.map(a => `
        <tr><th scope="row">${esc(display(a))}</th>${order.map(b => {
            if (a === b) return '<td class="self"></td>';
            const t = tally(between(a, b), a);
            if (!t.games) return '<td class="num muted">–</td>';
            return `<td class="num"${tint(t.points, t.games)} title="${t.w} won, ${t.d} drawn, ${t.l} lost">`
                + `<span class="strong">${fmtPoints(t.points)}</span> / ${t.games}</td>`;
        }).join('')}</tr>`).join('');

    const pairRows = pairs.map(([a, b]) => {
        const games = between(a, b);
        const t = tally(games, a);
        const asWhite = tally(games.filter(g => g.white === a), a);
        const asBlack = tally(games.filter(g => g.black === a), a);
        const plies = games.length ? Math.round(games.reduce((s, g) => s + g.plies, 0) / games.length) : 0;
        const reasons = Object.entries(games.reduce((acc, g) => ({ ...acc, [g.reason]: (acc[g.reason] ?? 0) + 1 }), {}))
            .sort((x, y) => y[1] - x[1]).map(([r, n]) => `${esc(REASONS[r] ?? r)} ${n}`).join(', ');
        const wdl = x => `${x.w} / ${x.d} / ${x.l}`;
        return `
        <tr><th scope="row">${esc(display(a))} – ${esc(display(b))}</th>
        <td class="num">${t.games}</td><td class="num">${wdl(t)}</td>
        <td class="num"${tint(t.points, t.games)}><span class="strong">${fmtPoints(t.points)}</span> – ${fmtPoints(t.games - t.points)}</td>
        <td class="num">${eloDiff(t.points, t.games)}</td>
        <td class="num">${wdl(asWhite)}</td><td class="num">${wdl(asBlack)}</td>
        <td class="num">${plies || '–'}</td><td class="reasons">${reasons || '–'}</td></tr>`;
    }).join('');

    const byReason = Object.entries(played.reduce((acc, g) => ({ ...acc, [g.reason]: (acc[g.reason] ?? 0) + 1 }), {}))
        .sort((x, y) => y[1] - x[1]);
    const reasonRows = byReason.map(([r, n]) => `<tr><th scope="row">${esc(REASONS[r] ?? r)}</th>`
        + `<td class="num">${n}</td><td class="num">${pct(n, played.length)}</td></tr>`).join('');

    const whiteWins = played.filter(g => g.result === '1-0').length;
    const blackWins = played.filter(g => g.result === '0-1').length;
    const draws = played.length - whiteWins - blackWins;

    const gameRows = data.results.map((g, i) => `
        <tr><td class="num">${i + 1}</td><td>${esc(display(g.white))}</td><td>${esc(display(g.black))}</td>
        <td class="num strong">${esc(g.result)}</td><td>${esc(REASONS[g.reason] ?? g.reason)}${g.error ? `: ${esc(g.error)}` : ''}${materialNote(g)}</td>
        <td class="num">${g.plies}</td><td class="num">${g.seconds.toFixed(1)}s</td>
        <td class="moves">${esc(g.moves.join(' '))}</td></tr>`).join('');

    const minutes = (new Date(data.finishedAt) - new Date(data.startedAt)) / 60000;
    const total = data.results.length + remaining;
    let status = '';
    if (remaining > 0 && interrupted) {
        status = `<p class="banner">Stopped early: ${data.results.length} of ${total} games played.</p>`;
    } else if (remaining > 0) {
        status = `<p class="banner">In progress: ${data.results.length} of ${total} games played. This page is rewritten after every game.</p>`;
    }

    return `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Bot tournament ${esc(data.startedAt.slice(0, 10))}</title>
<style>
  :root { color-scheme: light dark; --fg: #1d2129; --muted: #6b7280; --bg: #fafaf9; --card: #fff; --line: #e5e7eb; --accent: #2f6f4f; }
  @media (prefers-color-scheme: dark) { :root { --fg: #e5e7eb; --muted: #9ca3af; --bg: #16181d; --card: #1e2127; --line: #2e333b; --accent: #7cc49b; } }
  * { box-sizing: border-box; }
  body { margin: 0; font: 15px/1.5 system-ui, -apple-system, "Segoe UI", sans-serif; color: var(--fg); background: var(--bg); }
  main { max-width: 1100px; margin: 0 auto; padding: 32px 20px 64px; }
  h1 { font-size: 28px; margin: 0 0 4px; }
  h2 { font-size: 18px; margin: 36px 0 12px; }
  .sub { color: var(--muted); margin: 0 0 8px; }
  .banner { background: color-mix(in srgb, var(--accent) 15%, transparent); border-left: 3px solid var(--accent); padding: 8px 12px; border-radius: 4px; }
  .cards { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 12px; margin-top: 20px; }
  .card { background: var(--card); border: 1px solid var(--line); border-radius: 8px; padding: 12px 14px; }
  .card .v { font-size: 22px; font-weight: 600; font-variant-numeric: tabular-nums; }
  .card .k { color: var(--muted); font-size: 13px; }
  .scroll { overflow-x: auto; background: var(--card); border: 1px solid var(--line); border-radius: 8px; }
  table { border-collapse: collapse; width: 100%; }
  th, td { padding: 7px 12px; border-bottom: 1px solid var(--line); text-align: left; white-space: nowrap; }
  thead th { font-size: 13px; color: var(--muted); font-weight: 600; }
  tbody tr:last-child > * { border-bottom: none; }
  .num { text-align: right; font-variant-numeric: tabular-nums; }
  thead th.num { text-align: right; }
  .strong { font-weight: 600; }
  .muted { color: var(--muted); }
  .self { background: repeating-linear-gradient(45deg, transparent 0 6px, var(--line) 6px 7px); }
  .reasons { white-space: normal; color: var(--muted); font-size: 13px; min-width: 220px; }
  .moves { white-space: normal; font: 12px/1.4 ui-monospace, monospace; color: var(--muted); min-width: 360px; }
  .note { color: var(--muted); font-size: 13px; margin-top: 8px; }
  details summary { cursor: pointer; font-weight: 600; margin: 36px 0 12px; }
</style>
</head>
<body>
<main>
  <h1>Bot tournament</h1>
  <p class="sub">${esc(data.bots.map(display).join(', '))} · ${data.gamesPerPair} games per pair, colours alternating ·
    started ${esc(new Date(data.startedAt).toLocaleString('en-GB'))} · ${minutes.toFixed(0)} min on ${data.servers} server${data.servers === 1 ? '' : 's'}</p>
  ${status}
  <div class="cards">
    <div class="card"><div class="v">${played.length}</div><div class="k">games played</div></div>
    <div class="card"><div class="v">${pct(whiteWins, played.length)}</div><div class="k">white wins (${whiteWins})</div></div>
    <div class="card"><div class="v">${pct(blackWins, played.length)}</div><div class="k">black wins (${blackWins})</div></div>
    <div class="card"><div class="v">${pct(draws, played.length)}</div><div class="k">draws (${draws})</div></div>
    ${errors ? `<div class="card"><div class="v">${errors}</div><div class="k">games lost to errors (not scored)</div></div>` : ''}
  </div>

  <h2>Standings</h2>
  <div class="scroll"><table>
    <thead><tr><th class="num">#</th><th>Bot</th><th class="num">Games</th><th class="num">Won</th><th class="num">Drawn</th><th class="num">Lost</th><th class="num">Points</th><th class="num">Score</th></tr></thead>
    <tbody>${standingRows}</tbody>
  </table></div>

  <h2>Cross table</h2>
  <div class="scroll"><table>
    <thead><tr><th></th>${crossHead}</tr></thead>
    <tbody>${crossRows}</tbody>
  </table></div>
  <p class="note">Points the row bot scored against the column bot, out of the games they played. Hover a cell for won, drawn and lost.</p>

  <h2>Matches</h2>
  <div class="scroll"><table>
    <thead><tr><th>Pair</th><th class="num">Games</th><th class="num">W / D / L</th><th class="num">Score</th><th class="num">Elo diff</th>
      <th class="num">As white</th><th class="num">As black</th><th class="num">Avg plies</th><th>Endings</th></tr></thead>
    <tbody>${pairRows}</tbody>
  </table></div>
  <p class="note">Won, drawn and lost are from the first-named bot's side. Elo diff is the rating gap the score implies.</p>

  <h2>How games ended</h2>
  <div class="scroll"><table>
    <thead><tr><th>Ending</th><th class="num">Games</th><th class="num">Share</th></tr></thead>
    <tbody>${reasonRows}</tbody>
  </table></div>
  <p class="note">Draw offers are ignored: the bots offer and accept them at random, not on the position.
    A game still going after ${MAX_PLIES} plies is scored a draw; the game list shows the material balance it stopped at.</p>

  <details>
    <summary>All ${data.results.length} games</summary>
    <div class="scroll"><table>
      <thead><tr><th class="num">#</th><th>White</th><th>Black</th><th class="num">Result</th><th>Ending</th><th class="num">Plies</th><th class="num">Time</th><th>Moves</th></tr></thead>
      <tbody>${gameRows}</tbody>
    </table></div>
  </details>
</main>
</body>
</html>
`;
}

// ---------------------------------------------------------------- main
if (saved) {
    mkdirSync(dirname(OUT_HTML) || '.', { recursive: true });
    writeFileSync(OUT_HTML, renderHtml(saved, 0));
    console.log(`Report: ${OUT_HTML}`);
    process.exit(0);
}


process.on('SIGINT', () => {
    if (interrupted) process.exit(130);
    interrupted = true;
    console.log(`\nInterrupted after ${results.length} games; report written to ${OUT_HTML}`);
    writeReport();
    process.exit(130);
});

console.log(`${pairs.length} pairs × ${GAMES_PER_PAIR} games = ${jobs.length} games, `
    + `${PARALLEL} at a time on ${URLS.length} server${URLS.length === 1 ? '' : 's'}`);
await Promise.all(Array.from({ length: Math.min(PARALLEL, totalJobs) }, (_, i) => worker(i)));
writeReport();
console.log(`\nDone: ${results.length} games. Report: ${OUT_HTML}`);
