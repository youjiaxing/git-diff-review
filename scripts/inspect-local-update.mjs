#!/usr/bin/env node

import { createHash } from 'node:crypto';
import { createReadStream, existsSync, openSync, readSync, closeSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { homedir } from 'node:os';
import { basename, dirname, join, resolve } from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const pluginName = 'git-diff-review';
const pluginId = 'Git Diff Review';

function readJson(file, warnings) {
  if (!file) return null;
  try { return JSON.parse(readFileSync(file, 'utf8').replace(/^\uFEFF/, '')); }
  catch (error) {
    warnings.push(`${file}: ${error.code ?? error.message}`);
    return null;
  }
}

async function digest(file, warnings) {
  if (!file) return null;
  try {
    const hash = createHash('sha256');
    for await (const chunk of createReadStream(file)) hash.update(chunk);
    return hash.digest('hex').toUpperCase();
  } catch (error) { warnings.push(`${file}: ${error.code ?? error.message}`); return null; }
}

function canonical(file) {
  if (!file) return null;
  const value = resolve(file).replaceAll('\\', '/');
  return process.platform === 'win32' ? value.toLowerCase() : value;
}

// This adapter only reads process metadata. It never opens an IDE or stops a process.
export function probeWindowsProcesses(workerId) {
  if (process.platform !== 'win32') return { available: false, reason: 'Process inspection is currently supported on Windows only.', items: [] };
  const filter = `Name='goland64.exe'${Number.isSafeInteger(workerId) && workerId > 0 ? ` OR ProcessId=${workerId}` : ''}`;
  const script = `$ErrorActionPreference='Stop'; @(Get-CimInstance Win32_Process -Filter "${filter}" | ForEach-Object { [ordered]@{pid=[int]$_.ProcessId;executable=$_.ExecutablePath;commandLine=$_.CommandLine;startedAt=$_.CreationDate.ToUniversalTime().ToString('o')} }) | ConvertTo-Json -Depth 3 -Compress`;
  for (const command of [process.env.DIFFNAV_PWSH, 'pwsh', 'powershell'].filter(Boolean)) {
    const result = spawnSync(command, ['-NoProfile', '-NonInteractive', '-EncodedCommand', Buffer.from(script, 'utf16le').toString('base64')], {
      encoding: 'utf8', timeout: 15000, windowsHide: true, maxBuffer: 1024 * 1024,
    });
    if (result.status !== 0) continue;
    try {
      const parsed = JSON.parse(result.stdout.replace(/^\uFEFF/, '').trim() || '[]');
      return { available: true, items: Array.isArray(parsed) ? parsed : [parsed] };
    } catch { /* Try another installed adapter. */ }
  }
  return { available: false, reason: 'Could not read Windows process metadata.', items: [] };
}

function defaultPaths(dataDirectoryName) {
  if (process.platform === 'win32') return {
    config: join(process.env.APPDATA ?? join(homedir(), 'AppData', 'Roaming'), 'JetBrains', dataDirectoryName),
    system: join(process.env.LOCALAPPDATA ?? join(homedir(), 'AppData', 'Local'), 'JetBrains', dataDirectoryName),
  };
  if (process.platform === 'darwin') return {
    config: join(homedir(), 'Library', 'Application Support', 'JetBrains', dataDirectoryName),
    system: join(homedir(), 'Library', 'Caches', 'JetBrains', dataDirectoryName),
  };
  return {
    config: join(process.env.XDG_CONFIG_HOME ?? join(homedir(), '.config'), 'JetBrains', dataDirectoryName),
    system: join(process.env.XDG_CACHE_HOME ?? join(homedir(), '.cache'), 'JetBrains', dataDirectoryName),
  };
}

function readLogTail(file, warnings) {
  let handle;
  try {
    handle = openSync(file, 'r');
    const size = statSync(file).size;
    const buffer = Buffer.alloc(Math.min(size, 8 * 1024 * 1024));
    const bytes = readSync(handle, buffer, 0, buffer.length, Math.max(0, size - buffer.length));
    return buffer.subarray(0, bytes).toString('utf8');
  } catch (error) { warnings.push(`${file}: ${error.code ?? error.message}`); return ''; }
  finally { if (handle !== undefined) closeSync(handle); }
}

function loadedVersion(log, processes) {
  const entries = [...log.matchAll(/^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2},\d{3}).*Loaded custom plugins:.*$/gm)];
  const starts = [...log.matchAll(/^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2},\d{3}).* - #(?:[\w$]+\.)*AppStarter - PID:\s*(\d+)\s*$/gm)];
  const start = starts.at(-1);
  const lastEntry = entries.at(-1);
  const entry = lastEntry && (!start || lastEntry.index > start.index) ? lastEntry : null;
  const version = entry?.[0].trimEnd().match(/(?:plugins: |, )Git Diff Review \(([^)]+)\)(?:,|$)/)?.[1] ?? null;
  const timestamp = entry ? new Date(entry[1].replace(' ', 'T').replace(',', '.')).getTime() : NaN;
  const startupTime = start ? new Date(start[1].replace(' ', 'T').replace(',', '.')).getTime() : NaN;
  const logProcessId = start && entry ? Number(start[2]) : null;
  const matching = processes.filter(item => {
    const started = Date.parse(item.startedAt);
    return item.pid === logProcessId && Number.isFinite(timestamp) && Number.isFinite(startupTime)
      && startupTime >= started - 1000 && startupTime - started < 120000 && timestamp >= startupTime;
  });
  return {
    status: version && matching.length === 1 ? 'observed' : 'unconfirmed',
    version, logTime: entry?.[1] ?? null, logProcessId, processId: matching.length === 1 ? matching[0].pid : null,
    jarHash: null,
    note: 'A matching native AppStarter PID and process start time tie the startup log to a live IDE. The log reports a version, not the running JAR hash; missing session evidence stays unconfirmed.',
  };
}

/** Read-only snapshot. probeProcesses is injectable so tests never depend on or alter a daily IDE. */
export async function inspectLocalUpdate(options, { probeProcesses = probeWindowsProcesses } = {}) {
  const warnings = [];
  const product = options.idePath ? readJson(join(resolve(options.idePath), 'product-info.json'), warnings) : null;
  const dataDirectory = product?.dataDirectoryName;
  if (dataDirectory && (basename(dataDirectory) !== dataDirectory || /[\\/]/.test(dataDirectory) || ['.', '..'].includes(dataDirectory))) throw new Error('Unexpected IDE data directory name.');
  const defaults = dataDirectory ? defaultPaths(dataDirectory) : {};
  const systemPath = options.systemPath ? resolve(options.systemPath) : defaults.system;
  const pointerPath = systemPath ? join(systemPath, 'plugins', 'diffnav-offline-pending.json') : null;
  const pointer = !options.planPath && pointerPath && existsSync(pointerPath) ? readJson(pointerPath, warnings) : null;
  const planPath = options.planPath ? resolve(options.planPath) : pointer?.planPath;
  const plan = planPath ? readJson(planPath, warnings) : null;
  const configPath = options.configPath ? resolve(options.configPath) : (plan?.plugins ? dirname(plan.plugins) : defaults.config);
  if (!configPath) throw new Error('Specify --ide-path, --config-path, or --plan-path to locate the installation.');
  const statusPath = plan?.statusPath ?? pointer?.statusPath;
  const status = statusPath ? readJson(statusPath, warnings) : null;
  const workerId = Number(status?.processId ?? pointer?.processId);
  const probe = await probeProcesses(workerId);
  if (!probe.available) warnings.push(probe.reason);
  const worker = probe.items.find(item => item.pid === workerId);
  const command = worker?.commandLine?.replaceAll('\\', '/').replace(/\/+/g, '/').toLowerCase();
  const requestedPlan = planPath?.replaceAll('\\', '/').replace(/\/+/g, '/').toLowerCase();
  const identityMatches = worker && command && requestedPlan && command.includes(requestedPlan)
    && Number.isFinite(Date.parse(worker.startedAt)) && Number.isFinite(Date.parse(status?.time))
    && Date.parse(worker.startedAt) <= Date.parse(status.time) + 1000;
  const ideExecutable = plan?.ideExecutable ?? (product && options.idePath
    ? resolve(options.idePath, product.launch?.[0]?.launcherPath ?? 'bin/goland64.exe') : null);
  const ideProcesses = ideExecutable ? probe.items.filter(item => canonical(item.executable) === canonical(ideExecutable)) : [];
  const plugin = join(configPath, 'plugins', pluginName);
  let entries = [];
  try { entries = readdirSync(join(plugin, 'lib'), { withFileTypes: true }).filter(item => item.isFile() && item.name.endsWith('.jar')); }
  catch (error) { warnings.push(`${plugin}/lib: ${error.code ?? error.message}`); }
  const jars = await Promise.all(entries.map(async entry => {
    const file = join(plugin, 'lib', entry.name);
    return { path: file, versionFromFilename: entry.name.match(/^git-diff-review-(\d+\.\d+\.\d+)\.jar$/)?.[1] ?? null, sha256: await digest(file, warnings) };
  }));
  const archiveHash = await digest(plan?.archive, warnings);
  const installedMatches = plan?.jarHash && jars.length === 1 && jars[0].sha256
    ? jars[0].sha256.toUpperCase() === plan.jarHash.toUpperCase() : null;
  const logPath = options.logPath ? resolve(options.logPath) : systemPath ? join(systemPath, 'log', 'idea.log') : null;
  const loaded = loadedVersion(logPath ? readLogTail(logPath, warnings) : '', ideProcesses);
  return {
    inspectedAt: new Date().toISOString(), configPath, systemPath: systemPath ?? null,
    target: { version: plan?.version ?? null, archive: plan?.archive ?? null, expectedArchiveHash: plan?.archiveHash ?? null,
      actualArchiveHash: archiveHash, archiveMatches: archiveHash && plan?.archiveHash ? archiveHash.toUpperCase() === plan.archiveHash.toUpperCase() : null,
      expectedJarHash: plan?.jarHash ?? null },
    updater: { planPath: planPath ?? null, statusPath: statusPath ?? null, phase: status?.phase ?? 'unconfirmed',
      observedAt: status?.time ?? null, reportedWaitingReason: status?.waitingReason ?? 'unconfirmed',
      reportedWaitingDetails: status?.waitingDetails ?? [], workerId: Number.isSafeInteger(workerId) ? workerId : null,
      workerStatus: !probe.available ? 'unconfirmed' : !worker ? 'not_running' : identityMatches ? 'running' : 'identity_unconfirmed',
      message: status?.message ?? null },
    installed: { jars, matchesTarget: installedMatches, identity: jars.length === 1 && jars[0].sha256 ? 'observed' : 'unconfirmed' },
    ide: { processInspection: probe.available ? 'available' : 'unconfirmed', executable: ideExecutable,
      processes: ideProcesses.map(({ pid, startedAt, executable }) => ({ pid, startedAt, executable })) },
    loaded: { ...loaded, logPath }, warnings,
  };
}

function printSummary(report) {
  const reason = { target_process_running: '等待目标 GoLand 正常退出', jar_access_blocked: '等待已安装 JAR 的独占访问，持有者未确认' };
  console.log(`目标版本（更新计划）：${report.target.version ?? '未确认'}`);
  console.log(`归档 SHA256：${report.target.actualArchiveHash ?? '未确认'}；与计划一致：${report.target.archiveMatches === null ? '未确认' : report.target.archiveMatches ? '是' : '否'}`);
  console.log(`任务状态：${report.updater.phase}；助手进程：${report.updater.workerStatus}`);
  if (report.updater.phase === 'waiting') {
    console.log(`上次记录的等待原因：${reason[report.updater.reportedWaitingReason] ?? '未确认（旧助手未记录具体原因）'}；记录时间：${report.updater.observedAt ?? '未知'}`);
    for (const detail of report.updater.reportedWaitingDetails) console.log(`上次阻塞对象：${detail.path ?? `PID ${detail.processId}`}`);
    if (report.updater.workerStatus !== 'running') console.log('未确认有活跃更新助手；上述等待原因仅为历史记录。');
  }
  console.log(`安装文件：${report.installed.jars.map(item => `${item.versionFromFilename ?? '版本未知'} SHA256=${item.sha256 ?? '未确认'}`).join(', ') || '未找到'}`);
  console.log(`安装摘要与目标一致：${report.installed.matchesTarget === null ? '未确认' : report.installed.matchesTarget ? '是' : '否'}`);
  console.log(`启动日志：${pluginId} ${report.loaded.version ?? '未找到'}；对应当前进程：${report.loaded.status === 'observed' ? report.loaded.processId : '未确认'}`);
  console.log('运行中 JAR 摘要：未确认（启动日志仅报告版本）。');
  for (const warning of report.warnings) console.log(`未确认项：${warning}`);
}

async function main() {
  const options = {};
  const keys = { '--ide-path': 'idePath', '--config-path': 'configPath', '--system-path': 'systemPath', '--plan-path': 'planPath', '--log-path': 'logPath' };
  const args = process.argv.slice(2);
  for (let i = 0; i < args.length; i++) {
    if (args[i] === '--help' || args[i] === '-h') {
      console.log('Usage: node scripts/inspect-local-update.mjs --ide-path <IDE> [--config-path <dir>] [--system-path <dir>] [--plan-path <plan.json>] [--log-path <idea.log>] [--json]\nRead-only: compares update-plan and installed hashes, worker identity and current startup-log evidence.\nExplicit paths work on all Node.js platforms; live process inspection currently uses the Windows adapter.');
      return;
    }
    if (args[i] === '--json') { options.json = true; continue; }
    const key = keys[args[i]];
    if (!key || !args[i + 1] || args[i + 1].startsWith('--')) throw new Error(`Unknown option or missing value: ${args[i]}`);
    options[key] = args[++i];
  }
  const report = await inspectLocalUpdate(options);
  if (options.json) console.log(JSON.stringify(report, null, 2)); else printSummary(report);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(error => { console.error(`诊断失败：${error.message}`); process.exitCode = 1; });
}
