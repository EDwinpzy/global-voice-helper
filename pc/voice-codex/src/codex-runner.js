import { accessSync, constants as fsConstants, existsSync } from "node:fs";
import { mkdir, rm, writeFile } from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { VoiceCodexError, errorMessage } from "./errors.js";

export const MODEL_ID = "group/global-voice-helper";
export const DEFAULT_PROVIDER_BASE_URL = "http://127.0.0.1:3425/v1";
export const DEFAULT_SANDBOX_MODE = "workspace-write";
const SANDBOX_MODES = new Set(["read-only", "workspace-write", "danger-full-access"]);
const KILL_WAIT_MS = 5_000;

const WINDOWS_ENV_ALLOWLIST = new Set([
  "systemroot",
  "windir",
  "systemdrive",
  "comspec",
  "pathext",
  "userprofile",
  "homedrive",
  "homepath",
  "appdata",
  "localappdata",
  "temp",
  "tmp",
  "programfiles",
  "programfiles(x86)",
  "commonprogramfiles",
  "commonprogramfiles(x86)",
  "programdata",
  "number_of_processors",
  "processor_architecture",
  "os"
]);

const POSIX_ENV_ALLOWLIST = new Set(["home", "user", "logname", "lang", "lc_all", "tmpdir", "shell"]);

function isFile(filePath) {
  try {
    accessSync(filePath, fsConstants.F_OK);
    return true;
  } catch {
    return false;
  }
}

function pathDelimiter(platform) {
  return platform === "win32" ? ";" : ":";
}

function findPathValue(env) {
  for (const [key, value] of Object.entries(env)) {
    if (key.toLowerCase() === "path" && typeof value === "string") {
      return value;
    }
  }
  return "";
}

function copyAllowedEnv(baseEnv, platform) {
  const allowlist = platform === "win32" ? WINDOWS_ENV_ALLOWLIST : POSIX_ENV_ALLOWLIST;
  const copied = {};
  for (const [key, value] of Object.entries(baseEnv)) {
    if (typeof value !== "string") {
      continue;
    }
    const lower = key.toLowerCase();
    if (lower === "path" || !allowlist.has(lower)) {
      continue;
    }
    copied[key] = value;
  }
  return copied;
}

function resolvePlatformToolsDir(options) {
  const env = options.env;
  const platform = options.platform;
  const homeDir = options.homeDir;
  if (typeof env.VOICE_CODEX_ADB_DIR === "string" && env.VOICE_CODEX_ADB_DIR.length > 0) {
    return env.VOICE_CODEX_ADB_DIR;
  }
  const candidates = [];
  for (const root of [env.ANDROID_SDK_ROOT, env.ANDROID_HOME]) {
    if (typeof root === "string" && root.length > 0) {
      candidates.push(path.join(root, "platform-tools"));
    }
  }
  if (platform === "win32") {
    const localAppData = env.LOCALAPPDATA ?? path.join(homeDir, "AppData", "Local");
    candidates.push(path.join(localAppData, "Android", "Sdk", "platform-tools"));
  } else {
    candidates.push(path.join(homeDir, "Android", "Sdk", "platform-tools"));
  }
  return candidates.find((candidate) => existsSync(candidate)) ?? candidates[0] ?? "platform-tools";
}

export function resolveCodexExecutable(options = {}) {
  const env = options.env ?? process.env;
  const platform = options.platform ?? process.platform;
  const homeDir = options.homeDir ?? os.homedir();
  const explicit = options.executable ?? env.VOICE_CODEX_EXECUTABLE;
  if (typeof explicit === "string" && explicit.length > 0) {
    if (!isFile(explicit)) {
      throw new VoiceCodexError("CODEX_EXECUTABLE_NOT_FOUND", `Configured Codex executable does not exist: ${explicit}`);
    }
    return explicit;
  }

  const candidates = [];
  if (platform === "win32") {
    const appData = env.APPDATA ?? path.join(homeDir, "AppData", "Roaming");
    candidates.push(
      path.join(
        appData,
        "npm",
        "node_modules",
        "@openai",
        "codex",
        "node_modules",
        "@openai",
        "codex-win32-x64",
        "vendor",
        "x86_64-pc-windows-msvc",
        "bin",
        "codex.exe"
      )
    );
  }
  const executableNames = platform === "win32" ? ["codex.exe"] : ["codex"];
  for (const directory of findPathValue(env).split(pathDelimiter(platform))) {
    if (!directory) {
      continue;
    }
    for (const name of executableNames) {
      candidates.push(path.join(directory, name));
    }
  }
  const resolved = candidates.find((candidate) => isFile(candidate));
  if (!resolved) {
    throw new VoiceCodexError(
      "CODEX_EXECUTABLE_NOT_FOUND",
      "Native codex executable was not found; set VOICE_CODEX_EXECUTABLE to the native codex.exe path"
    );
  }
  return resolved;
}

function resolveTaskkillExecutable(options) {
  if (typeof options.taskkillExecutable === "string" && options.taskkillExecutable.length > 0) {
    return options.taskkillExecutable;
  }
  const systemRoot = options.env.SystemRoot ?? options.env.SYSTEMROOT ?? "C:\\Windows";
  const candidate = path.join(systemRoot, "System32", "taskkill.exe");
  return existsSync(candidate) ? candidate : "taskkill.exe";
}

function buildChildEnv(options) {
  const env = copyAllowedEnv(options.baseEnv, options.platform);
  const inheritedPath = findPathValue(options.baseEnv);
  const pathEntries = [options.platformToolsDir, inheritedPath].filter((entry) => entry && entry.length > 0);
  env.PATH = pathEntries.join(pathDelimiter(options.platform));
  env.CODEX_HOME = options.codexHome;
  env.NO_COLOR = "1";
  return env;
}

function buildTaskkillEnv(baseEnv, platform) {
  return copyAllowedEnv(baseEnv, platform);
}

function validateProviderBaseUrl(value) {
  let parsed;
  try {
    parsed = new URL(value);
  } catch {
    throw new VoiceCodexError("INVALID_PROVIDER_URL", `Invalid Magpie provider URL: ${value}`);
  }
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new VoiceCodexError("INVALID_PROVIDER_URL", "Magpie provider URL must use http or https");
  }
  return parsed.toString().replace(/\/$/, "");
}

function validateSandboxMode(value) {
  if (!SANDBOX_MODES.has(value)) {
    throw new VoiceCodexError(
      "INVALID_SANDBOX_MODE",
      `Sandbox mode must be one of: ${[...SANDBOX_MODES].join(", ")}`
    );
  }
  return value;
}

function tomlString(value) {
  return JSON.stringify(value);
}

export function buildConfigToml(options = {}) {
  const providerBaseUrl = validateProviderBaseUrl(options.providerBaseUrl ?? DEFAULT_PROVIDER_BASE_URL);
  const sandboxMode = validateSandboxMode(options.sandboxMode ?? DEFAULT_SANDBOX_MODE);
  return [
    `model = ${tomlString(MODEL_ID)}`,
    'model_provider = "magpie"',
    'approval_policy = "never"',
    `sandbox_mode = ${tomlString(sandboxMode)}`,
    "",
    "[model_providers.magpie]",
    'name = "Magpie Local"',
    `base_url = ${tomlString(providerBaseUrl)}`,
    'wire_api = "responses"',
    "requires_openai_auth = false",
    "",
    "[sandbox_workspace_write]",
    "network_access = true",
    ""
  ].join("\n");
}

export function buildCodexArgs(options) {
  const sandboxMode = validateSandboxMode(options.sandboxMode ?? DEFAULT_SANDBOX_MODE);
  const providerBaseUrl = validateProviderBaseUrl(options.providerBaseUrl ?? DEFAULT_PROVIDER_BASE_URL);
  return [
    "exec",
    "--json",
    "--ephemeral",
    "--ignore-user-config",
    "--skip-git-repo-check",
    "--ignore-rules",
    "--no-read-memories",
    "--no-subagents",
    "--web-search",
    "disabled",
    "--color",
    "never",
    "--sandbox",
    sandboxMode,
    "-c",
    `model_provider=${tomlString("magpie")}`,
    "-c",
    `model_providers.magpie.name=${tomlString("Magpie Local")}`,
    "-c",
    `model_providers.magpie.base_url=${tomlString(providerBaseUrl)}`,
    "-c",
    `model_providers.magpie.wire_api=${tomlString("responses")}`,
    "-c",
    "model_providers.magpie.requires_openai_auth=false",
    "-c",
    `approval_policy=${tomlString("never")}`,
    "-c",
    `sandbox_mode=${tomlString(sandboxMode)}`,
    "-c",
    "sandbox_workspace_write.network_access=true",
    ...((options.platform ?? process.platform) === "win32"
      ? ["-c", 'windows.sandbox="unelevated"']
      : []),
    "-m",
    MODEL_ID,
    "-C",
    options.workspaceDir,
    options.prompt
  ];
}

function withTimeout(promise, milliseconds) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error("operation timed out")), milliseconds);
    timer?.unref?.();
    Promise.resolve(promise).then(
      (value) => {
        clearTimeout(timer);
        resolve(value);
      },
      (error) => {
        clearTimeout(timer);
        reject(error);
      }
    );
  });
}

async function killProcessTree(proc, options) {
  const pid = proc.pid;
  if (options.platform === "win32" && Number.isInteger(pid) && pid > 0) {
    try {
      const killer = options.spawnImpl(
        [options.taskkillExecutable, "/PID", String(pid), "/T", "/F"],
        {
          stdin: "ignore",
          stdout: "ignore",
          stderr: "ignore",
          windowsHide: true,
          env: options.taskkillEnv
        }
      );
      const exitCode = await withTimeout(killer.exited, KILL_WAIT_MS);
      if (exitCode === 0) {
        return { killed: true, method: "taskkill" };
      }
    } catch {
    }
  }
  if (proc.exitCode !== null && proc.exitCode !== undefined) {
    return { killed: true, method: "already-exited" };
  }
  try {
    const result = proc.kill();
    return { killed: result !== false, method: "process.kill" };
  } catch (error) {
    if (proc.exitCode !== null && proc.exitCode !== undefined) {
      return { killed: true, method: "already-exited" };
    }
    throw new VoiceCodexError("PROCESS_KILL_FAILED", errorMessage(error));
  }
}

export function createBunCodexRunner(options = {}) {
  const baseEnv = options.env ?? process.env;
  const platform = options.platform ?? process.platform;
  const homeDir = options.homeDir ?? os.homedir();
  const spawnImpl = options.spawnImpl ?? Bun.spawn;
  if (typeof spawnImpl !== "function") {
    throw new VoiceCodexError("BUN_UNAVAILABLE", "Bun.spawn is required to launch Codex");
  }
  const providerBaseUrl = validateProviderBaseUrl(
    options.providerBaseUrl ?? DEFAULT_PROVIDER_BASE_URL
  );
  const sandboxMode = validateSandboxMode(
    options.sandboxMode ?? baseEnv.VOICE_CODEX_SANDBOX_MODE ?? DEFAULT_SANDBOX_MODE
  );
  const platformToolsDir = resolvePlatformToolsDir({
    env: baseEnv,
    platform,
    homeDir
  });
  const taskkillExecutable = resolveTaskkillExecutable({
    env: baseEnv,
    taskkillExecutable: options.taskkillExecutable
  });
  const argsPrefix = Array.isArray(options.argsPrefix) ? [...options.argsPrefix] : [];
  let resolvedExecutable = null;

  async function start(request) {
    const executable =
      resolvedExecutable ??
      (resolvedExecutable = resolveCodexExecutable({
        env: baseEnv,
        platform,
        homeDir,
        executable: options.executable
      }));
    const workspaceDir = path.join(request.runDir, "workspace");
    const codexHome = path.join(request.runDir, "codex-home");
    await mkdir(workspaceDir, { recursive: true });
    await mkdir(codexHome, { recursive: true });
    const configPath = path.join(codexHome, "config.toml");
    await writeFile(configPath, buildConfigToml({ providerBaseUrl, sandboxMode }), {
      encoding: "utf8",
      mode: 0o600
    });
    const childEnv = buildChildEnv({
      baseEnv,
      platform,
      codexHome,
      platformToolsDir
    });
    const codexArgs = buildCodexArgs({
      prompt: request.prompt,
      workspaceDir,
      sandboxMode,
      providerBaseUrl,
      platform
    });
    const command = [executable, ...argsPrefix, ...codexArgs];
    let proc;
    try {
      proc = spawnImpl(command, {
        cwd: workspaceDir,
        env: childEnv,
        stdin: "ignore",
        stdout: "pipe",
        stderr: "pipe",
        windowsHide: true
      });
    } catch (error) {
      throw new VoiceCodexError("CODEX_SPAWN_FAILED", errorMessage(error));
    }
    const taskkillEnv = buildTaskkillEnv(baseEnv, platform);
    return {
      pid: proc.pid,
      stdout: proc.stdout,
      stderr: proc.stderr,
      exited: Promise.resolve(proc.exited),
      kill: () =>
        killProcessTree(proc, {
          platform,
          spawnImpl,
          taskkillExecutable,
          taskkillEnv
        }),
      cleanup: () => rm(request.runDir, { recursive: true, force: true })
    };
  }

  async function cleanup(runDir) {
    await rm(runDir, { recursive: true, force: true });
  }

  return { start, cleanup, platformToolsDir, providerBaseUrl, sandboxMode };
}
