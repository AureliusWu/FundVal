import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { basename, isAbsolute } from 'node:path';

const RELEASE = 'io.github.aureliuswu.fundval';
const PREVIEW = RELEASE + '.nativepreview';
const MIN_API = 26;

function readInteger(output, field) {
  const value = output.trim();
  if (!/^(0|[1-9][0-9]{0,9})$/.test(value)) throw new Error(field + ' 未返回可识别的数值。');
  return Number(value);
}

function packageVersion(output, id) {
  const rows = output.trim().split(/\r?\n/).filter(Boolean);
  let version = null;
  for (const row of rows) {
    const match = /^package:([a-zA-Z0-9_.]+)\s+versionCode:([0-9]+)$/.exec(row.trim());
    if (!match) throw new Error('无法确认应用安装状态：包版本输出无法解析。');
    if (match[1] !== id) continue;
    if (version !== null) throw new Error('无法确认应用安装状态：有重复结果。');
    version = readInteger(match[2], '应用版本');
  }
  return version;
}

function preflight(run, serial) {
  if (!/^[a-zA-Z0-9_-]{1,128}$/.test(serial) || /^emulator-/i.test(serial)) {
    throw new Error('请提供已核对的 USB 序列号，不能使用模拟器或网络地址。');
  }
  const list = run(['devices', '-l'], '列出 ADB 设备');
  if (!list.split(/\r?\n/).some(line => line.trim() === 'List of devices attached')) {
    throw new Error('无法确认 ADB 设备列表。');
  }
  const rows = list.split(/\r?\n/).map(line => line.trim().split(/\s+/)).filter(([s]) => s === serial);
  if (rows.length !== 1 || rows[0][1] !== 'device') {
    throw new Error('指定设备未唯一匹配或未授权在线；请确认数据线和手机上的 USB 调试授权。');
  }
  if (run(['-d', 'get-serialno'], '确认唯一 USB 设备').trim() !== serial) {
    throw new Error('指定序列号与唯一的 USB 设备不一致。');
  }

  const shell = (args, label) => run(['-s', serial, 'shell', ...args], label);
  const api = readInteger(shell(['getprop', 'ro.build.version.sdk'], '读取 Android API'), 'Android API');
  if (api < MIN_API) throw new Error('Android API 低于已知的最低门槛 ' + MIN_API + '。');

  const userId = readInteger(shell(['am', 'get-current-user'], '读取当前 Android 用户'), 'Android 用户');
  const version = id => packageVersion(shell(
    ['pm', 'list', 'packages', '--user', String(userId), '--show-versioncode', id],
    '读取指定应用版本',
  ), id);

  return { status: 'read_only_preflight', api, releaseVersionCode: version(RELEASE), previewVersionCode: version(PREVIEW) };
}

function localAdb(adb) {
  if (!isAbsolute(adb) || !/^adb(?:\.exe)?$/i.test(basename(adb))) {
    throw new Error('请使用官方 Platform-Tools 中 adb 或 adb.exe 的绝对路径。');
  }
  const env = { ...process.env };
  for (const key of ['ADB_SERVER_SOCKET', 'ANDROID_ADB_SERVER_ADDRESS', 'ANDROID_ADB_SERVER_PORT', 'ADB_SERVER_PORT', 'ANDROID_SERIAL']) {
    delete env[key];
  }
  return (args, label) => {
    const result = spawnSync(adb, args, { encoding: 'utf8', timeout: 10_000, windowsHide: true, env });
    if (result.error || result.status !== 0) throw new Error(label + '失败；请在本地核对同一 adb 和唯一 USB 设备。');
    return result.stdout;
  };
}

function selfTest() {
  const serial = 'USBTEST01';
  const route = args => args.join(' ');
  const properties = ['-s', serial, 'shell', 'getprop', 'ro.build.version.sdk'];
  const user = ['-s', serial, 'shell', 'am', 'get-current-user'];
  const versionArgs = id => ['-s', serial, 'shell', 'pm', 'list', 'packages', '--user', '10', '--show-versioncode', id];
  const list = 'List of devices attached\r\n';
  const answers = new Map([
    ['devices -l', list + 'emulator-5554 device model:MuMu\r\nUSBTEST01 device model:Android\r\n'],
    ['-d get-serialno', serial + '\r\n'],
    [route(properties), '35\n'],
    [route(user), '10\n'],
    [route(versionArgs(RELEASE)), 'package:' + RELEASE + ' versionCode:16000107\r\n'],
    [route(versionArgs(PREVIEW)), ''],
  ]);
  const fixture = (changes = []) => {
    const responses = new Map([...answers, ...changes]);
    const calls = [];
    return { calls, run: args => {
      const key = route(args);
      calls.push(key);
      assert.ok(responses.has(key));
      return responses.get(key);
    } };
  };
  const success = fixture();
  assert.deepEqual(preflight(success.run, serial), {
    status: 'read_only_preflight', api: 35, releaseVersionCode: 16000107, previewVersionCode: null,
  });
  assert.deepEqual(success.calls, [...answers.keys()]);
  const both = fixture([
    [route(properties), '26\n'],
    [route(versionArgs(RELEASE)), 'package:' + RELEASE + ' versionCode:16000107\npackage:' + PREVIEW + ' versionCode:7\n'],
    [route(versionArgs(PREVIEW)), 'package:' + PREVIEW + ' versionCode:7\n'],
  ]);
  assert.equal(preflight(both.run, serial).previewVersionCode, 7);
  for (const unsafe of ['emulator-5554', '127.0.0.1:5555', '-s; echo']) {
    const f = fixture();
    assert.throws(() => preflight(f.run, unsafe), /USB 序列号/);
    assert.equal(f.calls.length, 0);
  }
  for (const entry of ['USBTEST01 unauthorized', 'USBTEST01 offline', 'emulator-5554 device', 'USBTEST01 device\nUSBTEST01 device']) {
    const f = fixture([['devices -l', list + entry + '\n']]);
    assert.throws(() => preflight(f.run, serial), /未唯一匹配或未授权/);
    assert.deepEqual(f.calls, ['devices -l']);
  }
  const mismatch = fixture([['-d get-serialno', 'OTHERUSB\n']]);
  assert.throws(() => preflight(mismatch.run, serial), /不一致/);
  assert.deepEqual(mismatch.calls, ['devices -l', '-d get-serialno']);
  const oldApi = fixture([[route(properties), '25\n']]);
  assert.throws(() => preflight(oldApi.run, serial), /低于/);
  assert.deepEqual(oldApi.calls, ['devices -l', '-d get-serialno', route(properties)]);
  const ambiguous = fixture([[route(versionArgs(RELEASE)), 'Error: unknown option\n']]);
  assert.throws(() => preflight(ambiguous.run, serial), /输出无法解析/);
  assert.throws(() => localAdb('adb'), /绝对路径/);
  console.log('Android ADB preflight self-test passed (synthetic responses; no device accessed).');
}

try {
  const args = process.argv.slice(2);
  if (args.length === 1 && args[0] === '--self-test') {
    selfTest();
  } else if (args.length === 2) {
    console.log(JSON.stringify(preflight(localAdb(args[0]), args[1])));
  } else {
    throw new Error('用法：node scripts/android-adb-preflight.mjs <adb绝对路径> <USB序列号> 或 --self-test');
  }
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
