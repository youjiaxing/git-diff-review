import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdtempSync, mkdirSync, writeFileSync, rmSync, readFileSync, readdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { inspectLocalUpdate } from './inspect-local-update.mjs';

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'diffnav-inspect-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const config = join(root, 'custom-config');
  const system = join(root, 'system');
  const jar = join(config, 'plugins', 'git-diff-review', 'lib', 'git-diff-review-0.3.21.jar');
  const archive = join(root, 'payload.zip');
  const planPath = join(root, 'plan.json');
  const statusPath = join(root, 'status.json');
  const logPath = join(system, 'log', 'idea.log');
  const executable = join(root, 'GoLand', 'bin', 'goland64.exe');
  const startedAt = new Date(2026, 10, 23, 16, 17, 45).toISOString();
  function write(file, value) { mkdirSync(dirname(file), { recursive: true }); writeFileSync(file, value); }
  const hash = value => createHash('sha256').update(value).digest('hex').toUpperCase();
  const plan = { version: '0.3.21', archive, archiveHash: hash('verified archive'), jarHash: hash('verified jar'),
    plugins: join(config, 'plugins'), statusPath, ideExecutable: executable };
  const status = { phase: 'waiting', version: '0.3.21', processId: 123, time: startedAt,
    waitingReason: 'target_process_running', waitingDetails: [{ processId: 456 }] };
  const items = [
    { pid: 123, executable: join(root, 'pwsh.exe'), commandLine: `pwsh -File worker.ps1 -PlanPath "${planPath}"`, startedAt },
    { pid: 456, executable, commandLine: 'goland64.exe', startedAt },
  ];
  write(jar, 'verified jar'); write(archive, 'verified archive');
  write(planPath, JSON.stringify(plan)); write(statusPath, JSON.stringify(status));
  write(logPath, '2026-11-23 16:17:45,777 [17] INFO - #c.i.p.i.b.AppStarter - PID: 456\r\n'
    + '2026-11-23 16:17:46,079 [319] INFO - #AppStarter - Loaded custom plugins: Example (1), Git Diff Review (0.3.21)\r\n');
  return { root, config, system, jar, archive, planPath, statusPath, logPath, plan, status, items, write,
    options: { planPath, systemPath: system }, probe: () => ({ available: true, items }) };
}

test('compares real payload hashes, uses custom plan config, and ties CRLF log to current startup', async t => {
  const f = fixture(t);
  const before = readFileSync(f.statusPath);
  const report = await inspectLocalUpdate(f.options, { probeProcesses: f.probe });
  assert.equal(report.configPath, f.config);
  assert.equal(report.target.archiveMatches, true);
  assert.equal(report.installed.matchesTarget, true);
  assert.equal(report.loaded.status, 'observed');
  assert.equal(report.loaded.version, '0.3.21');
  assert.equal(report.loaded.processId, 456);
  assert.equal(report.loaded.jarHash, null);
  assert.equal(report.updater.workerStatus, 'running');
  assert.deepEqual(readFileSync(f.statusPath), before, 'inspection must not rewrite status');
});

test('same version with different bytes is a mismatch, not an installed success', async t => {
  const f = fixture(t);
  f.write(f.jar, 'older build with same version');
  f.write(f.archive, 'changed archive');
  const report = await inspectLocalUpdate(f.options, { probeProcesses: f.probe });
  assert.equal(report.installed.matchesTarget, false);
  assert.equal(report.target.archiveMatches, false);
  assert.equal(report.loaded.jarHash, null);
});

test('persisted waiting and reused worker PID do not imply a live updater', async t => {
  const f = fixture(t);
  f.items.shift();
  let report = await inspectLocalUpdate(f.options, { probeProcesses: f.probe });
  assert.equal(report.updater.phase, 'waiting');
  assert.equal(report.updater.workerStatus, 'not_running');
  f.items.push({ pid: 123, commandLine: 'unrelated process', startedAt: f.status.time });
  report = await inspectLocalUpdate(f.options, { probeProcesses: f.probe });
  assert.equal(report.updater.workerStatus, 'identity_unconfirmed');
});

test('an old startup log is not attributed to a newer running IDE', async t => {
  const f = fixture(t);
  f.items[1].startedAt = new Date(2026, 10, 23, 17, 0, 0).toISOString();
  const report = await inspectLocalUpdate(f.options, { probeProcesses: f.probe });
  assert.equal(report.loaded.version, '0.3.21');
  assert.equal(report.loaded.status, 'unconfirmed');
  assert.equal(report.loaded.processId, null);
});

test('legacy state, missing files and unavailable process inspection stay unconfirmed', async t => {
  const f = fixture(t);
  delete f.status.waitingReason; delete f.status.waitingDetails;
  f.write(f.statusPath, JSON.stringify(f.status)); rmSync(f.archive);
  const report = await inspectLocalUpdate(f.options, { probeProcesses: () => ({ available: false, reason: 'No adapter', items: [] }) });
  assert.equal(report.updater.reportedWaitingReason, 'unconfirmed');
  assert.equal(report.updater.workerStatus, 'unconfirmed');
  assert.equal(report.target.archiveMatches, null);
  assert.equal(report.loaded.status, 'unconfirmed');
  assert.ok(report.warnings.some(item => item.includes('ENOENT')));
});

test('a newer startup without the plugin cannot reuse an older loaded-plugin entry', async t => {
  const f = fixture(t);
  f.write(f.logPath, readFileSync(f.logPath, 'utf8')
    + '2026-11-23 16:18:00,000 [319] INFO - #AppStarter - Loaded custom plugins: Example (1)\n');
  const report = await inspectLocalUpdate(f.options, { probeProcesses: f.probe });
  assert.equal(report.loaded.version, null);
  assert.equal(report.loaded.status, 'unconfirmed');
});

test('multiple plugin JARs cannot be reported as an exact target installation', async t => {
  const f = fixture(t);
  f.write(join(dirname(f.jar), 'git-diff-review-0.3.20.jar'), 'extra stale jar');
  const before = readdirSync(dirname(f.jar));
  const report = await inspectLocalUpdate(f.options, { probeProcesses: f.probe });
  assert.equal(report.installed.identity, 'unconfirmed');
  assert.notEqual(report.installed.matchesTarget, true);
  assert.deepEqual(readdirSync(dirname(f.jar)), before);
});

test('a different configuration log with a nearby startup time cannot identify the current IDE', async t => {
  const f = fixture(t);
  const otherLog = join(f.root, 'other-config', 'log', 'idea.log');
  f.write(otherLog, readFileSync(f.logPath, 'utf8').replace('PID: 456', 'PID: 789'));
  const report = await inspectLocalUpdate({ ...f.options, logPath: otherLog }, { probeProcesses: f.probe });
  assert.equal(report.loaded.version, '0.3.21');
  assert.equal(report.loaded.logProcessId, 789);
  assert.equal(report.loaded.status, 'unconfirmed');
  assert.equal(report.loaded.processId, null);
});

test('a version line without a native startup PID stays unconfirmed', async t => {
  const f = fixture(t);
  f.write(f.logPath, readFileSync(f.logPath, 'utf8').split('\r\n').slice(1).join('\r\n'));
  const report = await inspectLocalUpdate(f.options, { probeProcesses: f.probe });
  assert.equal(report.loaded.version, '0.3.21');
  assert.equal(report.loaded.status, 'unconfirmed');
});

test('a new startup without a plugin list cannot reuse the previous session version', async t => {
  const f = fixture(t);
  f.write(f.logPath, readFileSync(f.logPath, 'utf8')
    + '2026-11-23 16:18:00,000 [17] INFO - #AppStarter - PID: 999\n');
  const report = await inspectLocalUpdate(f.options, { probeProcesses: f.probe });
  assert.equal(report.loaded.version, null);
  assert.equal(report.loaded.status, 'unconfirmed');
});
