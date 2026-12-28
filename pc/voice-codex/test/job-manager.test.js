import { afterEach, describe, expect, test } from "bun:test";
import { createHash, randomUUID } from "node:crypto";
import { existsSync } from "node:fs";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { createBunCodexRunner, MODEL_ID } from "../src/codex-runner.js";
import { buildVoicePrompt, createJobManager } from "../src/job-manager.js";

const fixturePath = fileURLToPath(new URL("./fixtures/fake-codex.js", import.meta.url));
const temporaryRoots = [];
const TERMINAL_STATUSES = new Set(["succeeded", "failed", "cancelled", "timed_out", "interrupted"]);

function sleep(milliseconds) {
  return new Promise((resolve) => setTimeout(resolve, milliseconds));
}

async function waitFor(predicate, timeoutMs = 5_000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const value = await predicate();
    if (value) {
      return value;
    }
    await sleep(25);
  }
  throw new Error("condition was not met before timeout");
}

async function waitForTerminal(manager, requestId) {
  return waitFor(async () => {
    const job = await manager.get({ requestId });
    return TERMINAL_STATUSES.has(job.status) ? job : null;
  });
}

function isProcessAlive(pid) {
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}

async function cleanupPids(markerDir) {
  for (const name of ["parent.pid", "child.pid", "grandchild.pid"]) {
    try {
      const raw = await readFile(path.join(markerDir, name), "utf8");
      const pid = Number(raw);
      if (Number.isInteger(pid) && pid > 0 && isProcessAlive(pid)) {
        try {
          process.kill(pid);
        } catch {}
      }
    } catch {}
  }
}

async function createHarness(options = {}) {
  const root = await mkdtemp(path.join(os.tmpdir(), "voice-codex-test-"));
  temporaryRoots.push(root);
  const markerDir = path.join(root, "markers");
  const stateDir = path.join(root, "state");
  const adbDir = path.join(root, "adb");
  await mkdir(markerDir, { recursive: true });
  await mkdir(adbDir, { recursive: true });
  const capturedSpawns = [];
  const baseEnv = {
    ...process.env,
    VOICE_CODEX_ADB_DIR: adbDir,
    OPENAI_API_KEY: "secret-should-not-leak",
    VOICE_CODEX_TEST_SECRET: "secret-should-not-leak"
  };
  const runner = createBunCodexRunner({
    executable: process.execPath,
    argsPrefix: [fixturePath, "--marker-dir", markerDir],
    env: baseEnv,
    spawnImpl(command, spawnOptions) {
      capturedSpawns.push({ command: [...command], options: spawnOptions });
      return Bun.spawn(command, spawnOptions);
    }
  });
  const manager = await createJobManager({
    stateDir,
    runner,
    maxConcurrent: options.maxConcurrent ?? 1,
    maxQueueLength: options.maxQueueLength ?? 8,
    jobTimeoutMs: options.jobTimeoutMs ?? 5_000
  });
  return { root, markerDir, stateDir, adbDir, runner, manager, capturedSpawns, baseEnv };
}

afterEach(async () => {
  while (temporaryRoots.length > 0) {
    const root = temporaryRoots.pop();
    const markerDir = path.join(root, "markers");
    await cleanupPids(markerDir);
    await rm(root, { recursive: true, force: true });
  }
});

describe("voice Codex job manager", () => {
  test("launches silently, isolates CODEX_HOME/env, and parses streamed JSONL", async () => {
    const harness = await createHarness();
    const history = [{ user: "之前问过什么", assistant: "之前回答过" }];
    const started = await harness.manager.start({
      requestId: "req-success",
      prompt: "[[mode:succeed]][[answer:投影仪已打开哔哩哔哩。]] 打开哔哩哔哩",
      history
    });
    expect(started.requestId).toBe("req-success");
    expect(started.reused).toBe(false);
    expect(Object.hasOwn(started, "jobId")).toBe(false);
    const completed = await waitForTerminal(harness.manager, "req-success");
    expect(completed.status).toBe("succeeded");
    expect(completed.answer).toBe("投影仪已打开哔哩哔哩。");
    expect(completed.threadId).toBe("fake-thread-1");
    expect(Object.hasOwn(completed, "errorCode")).toBe(false);

    const metadata = JSON.parse(await readFile(path.join(harness.markerDir, "metadata.json"), "utf8"));
    expect(metadata.model).toBe(MODEL_ID);
    expect(metadata.sandbox).toBe("workspace-write");
    expect(metadata.codexArgs).toContain("--json");
    expect(metadata.codexArgs).toContain("--ephemeral");
    expect(metadata.codexArgs).toContain("--ignore-user-config");
    expect(metadata.codexArgs).toContain("--skip-git-repo-check");
    expect(metadata.codexArgs).toContain("--ignore-rules");
    expect(metadata.codexArgs).toContain("--no-read-memories");
    expect(metadata.codexArgs).toContain("--no-subagents");
    expect(metadata.codexArgs).toContain("disabled");
    expect(metadata.codexArgs).toContain('model_provider="magpie"');
    expect(metadata.codexArgs).toContain('model_providers.magpie.base_url="http://127.0.0.1:3425/v1"');
    expect(metadata.codexArgs).toContain("model_providers.magpie.requires_openai_auth=false");
    expect(metadata.codexArgs).toContain('approval_policy="never"');
    expect(metadata.codexArgs).toContain('sandbox_mode="workspace-write"');
    if (process.platform === "win32") {
      expect(metadata.codexArgs).toContain('windows.sandbox="unelevated"');
    }
    expect(metadata.config).toContain(`model = "${MODEL_ID}"`);
    expect(metadata.config).toContain('base_url = "http://127.0.0.1:3425/v1"');
    expect(metadata.config).toContain("requires_openai_auth = false");
    expect(metadata.config).toContain("network_access = true");
    expect(metadata.config).toContain('approval_policy = "never"');
    expect(metadata.config).toContain('sandbox_mode = "workspace-write"');
    expect(metadata.codexHome.startsWith(path.join(harness.stateDir, "runs"))).toBe(true);
    expect(metadata.hasOpenAiApiKey).toBe(false);
    expect(metadata.hasTestSecret).toBe(false);
    expect(metadata.envKeys).not.toContain("OPENAI_API_KEY");
    expect(metadata.envKeys).not.toContain("VOICE_CODEX_TEST_SECRET");
    expect(metadata.path.split(path.delimiter)[0]).toBe(harness.adbDir);

    const launch = harness.capturedSpawns[0];
    expect(launch.options.windowsHide).toBe(true);
    expect(launch.options.stdin).toBe("ignore");
    expect(launch.options.stdout).toBe("pipe");
    expect(launch.options.stderr).toBe("pipe");
    expect(launch.command).toContain("-m");
    expect(launch.command).toContain(MODEL_ID);

    const prompt = buildVoicePrompt("打开哔哩哔哩", history, "192.0.2.10:5555");
    expect(prompt).toContain("打开哔哩哔哩");
    expect(prompt).toContain("之前问过什么");
    expect(prompt).toContain("之前回答过");
    expect(prompt).toContain("-s 192.0.2.10:5555");
    expect(prompt).toContain("Never touch another device");
    expect(buildVoicePrompt("打开设置")).toContain("do not run ADB");

    const chunked = await harness.manager.start({
      requestId: "req-chunked",
      prompt: "[[mode:chunked]][[answer:分块返回结果]] 测试分块",
      history: []
    });
    const chunkedResult = await waitForTerminal(harness.manager, chunked.requestId);
    expect(chunkedResult.status).toBe("succeeded");
    expect(chunkedResult.answer).toBe("分块返回结果");
  });

  test("supports requestId idempotency, queued jobs, and queue cancellation", async () => {
    const harness = await createHarness({ maxConcurrent: 1, maxQueueLength: 1 });
    const running = await harness.manager.start({
      requestId: "req-running",
      prompt: "[[mode:hang]] 第一项",
      history: []
    });
    expect(running.status).toBe("running");
    await waitFor(async () => existsSync(path.join(harness.markerDir, "parent.pid")));

    const repeated = await harness.manager.start({
      requestId: "req-running",
      prompt: "[[mode:hang]] 第一项",
      history: []
    });
    expect(repeated.reused).toBe(true);
    expect(repeated.status).toBe("running");

    await expect(
      harness.manager.start({
        requestId: "req-running",
        prompt: "[[mode:hang]] 不同内容",
        history: []
      })
    ).rejects.toThrow("REQUEST_ID_CONFLICT");

    const queued = await harness.manager.start({
      requestId: "req-queued",
      prompt: "[[mode:fallback]][[answer:排队后执行成功]] 第二项",
      history: []
    });
    expect(queued.status).toBe("queued");
    expect((await harness.manager.get({ requestId: "req-queued" })).status).toBe("queued");

    const repeatedQueued = await harness.manager.start({
      requestId: "req-queued",
      prompt: "[[mode:fallback]][[answer:排队后执行成功]] 第二项",
      history: []
    });
    expect(repeatedQueued.reused).toBe(true);
    expect(repeatedQueued.status).toBe("queued");

    await expect(
      harness.manager.start({
        requestId: "req-overflow",
        prompt: "[[mode:fallback]] 队列已满",
        history: []
      })
    ).rejects.toThrow("VOICE_CODEX_QUEUE_FULL");

    const cancelledQueued = await harness.manager.cancel({ requestId: "req-queued" });
    expect(cancelledQueued.status).toBe("cancelled");
    expect(cancelledQueued.alreadyTerminal).toBe(false);
    expect((await harness.manager.cancel({ requestId: "req-queued" })).alreadyTerminal).toBe(true);

    const queuedAgain = await harness.manager.start({
      requestId: "req-queued-again",
      prompt: "[[mode:fallback]][[answer:排队后执行成功]] 第二项",
      history: []
    });
    expect(queuedAgain.status).toBe("queued");

    const cancelledRunning = await harness.manager.cancel({ requestId: "req-running" });
    expect(cancelledRunning.status).toBe("cancelled");
    expect(cancelledRunning.alreadyTerminal).toBe(false);
    expect((await harness.manager.cancel({ requestId: "req-running" })).alreadyTerminal).toBe(true);

    const completed = await waitForTerminal(harness.manager, "req-queued-again");
    expect(completed.status).toBe("succeeded");
    expect(completed.answer).toBe("排队后执行成功");
  });

  test("cancel terminates the complete process tree", async () => {
    const harness = await createHarness();
    await harness.manager.start({
      requestId: "req-tree",
      prompt: "[[mode:tree]] 启动子进程",
      history: []
    });
    await waitFor(async () => {
      return (
        existsSync(path.join(harness.markerDir, "parent.pid")) &&
        existsSync(path.join(harness.markerDir, "child.pid")) &&
        existsSync(path.join(harness.markerDir, "grandchild.pid"))
      );
    });
    const pids = await Promise.all(
      ["parent.pid", "child.pid", "grandchild.pid"].map(async (name) =>
        Number(await readFile(path.join(harness.markerDir, name), "utf8"))
      )
    );
    expect(pids.every((pid) => Number.isInteger(pid) && pid > 0 && isProcessAlive(pid))).toBe(true);

    const cancelled = await harness.manager.cancel({ requestId: "req-tree" });
    expect(cancelled.status).toBe("cancelled");
    expect(cancelled.killConfirmed).toBe(true);
    await waitFor(() => pids.every((pid) => !isProcessAlive(pid)));
    expect((await harness.manager.get({ requestId: "req-tree" })).status).toBe("cancelled");
  });

  test("enforces total timeout and marks the task timed_out", async () => {
    const harness = await createHarness({ jobTimeoutMs: 250 });
    await harness.manager.start({
      requestId: "req-timeout",
      prompt: "[[mode:hang]] 永不完成",
      history: []
    });
    await waitFor(async () => existsSync(path.join(harness.markerDir, "parent.pid")));
    const pid = Number(await readFile(path.join(harness.markerDir, "parent.pid"), "utf8"));
    const timedOut = await waitForTerminal(harness.manager, "req-timeout");
    expect(timedOut.status, JSON.stringify(timedOut)).toBe("timed_out");
    expect(timedOut.errorCode).toBe("TIMEOUT");
    expect(Object.hasOwn(timedOut, "answer")).toBe(false);
    await waitFor(() => !isProcessAlive(pid));
  });

  test("maps failures and invalid arguments to contract fields", async () => {
    const harness = await createHarness();
    await harness.manager.start({
      requestId: "req-fail",
      prompt: "[[mode:turnfail]] 失败任务",
      history: []
    });
    const failed = await waitForTerminal(harness.manager, "req-fail");
    expect(failed.status).toBe("failed");
    expect(failed.errorCode).toBe("CODEX_TURN_FAILED");
    expect(failed.errorMessage).toContain("模拟 Codex 失败");

    await expect(
      harness.manager.start({ requestId: "req-invalid", prompt: "   ", history: [] })
    ).rejects.toThrow("INVALID_ARGUMENTS");
    await expect(
      harness.manager.start({
        requestId: "req-history",
        prompt: "测试",
        history: [{ user: "用户", assistant: 123 }]
      })
    ).rejects.toThrow("INVALID_ARGUMENTS");
    await expect(harness.manager.get({})).rejects.toThrow("INVALID_ARGUMENTS");
    await expect(harness.manager.get({ requestId: "missing" })).rejects.toThrow("JOB_NOT_FOUND");
  });

  test("recovers stale running and queued states as interrupted after a host restart", async () => {
    const root = await mkdtemp(path.join(os.tmpdir(), "voice-codex-recovery-test-"));
    temporaryRoots.push(root);
    const stateDir = path.join(root, "state");
    const runtimeDir = path.join(stateDir, "runs");
    const runningJobId = randomUUID();
    const queuedJobId = randomUUID();
    const runningRequestId = "req-recovered";
    const queuedRequestId = "req-recovered-queued";
    const runningPrompt = "重启前的任务";
    const queuedPrompt = "重启前排队任务";
    const staleRunDir = path.join(runtimeDir, runningJobId);
    const staleQueuedRunDir = path.join(runtimeDir, queuedJobId);
    await mkdir(stateDir, { recursive: true });
    await mkdir(staleRunDir, { recursive: true });
    await mkdir(staleQueuedRunDir, { recursive: true });
    await writeFile(path.join(staleRunDir, "marker.txt"), "stale");
    await writeFile(path.join(staleQueuedRunDir, "marker.txt"), "stale");
    const timestamp = Date.now() - 1_000;
    const hash = (prompt) =>
      createHash("sha256").update(JSON.stringify({ prompt, history: [] }), "utf8").digest("hex");
    await writeFile(
      path.join(stateDir, `${runningJobId}.json`),
      JSON.stringify({
        jobId: runningJobId,
        requestId: runningRequestId,
        requestHash: hash(runningPrompt),
        status: "running",
        answer: null,
        error: null,
        threadId: null,
        createdAt: timestamp,
        startedAt: timestamp,
        finishedAt: null,
        updatedAt: timestamp
      })
    );
    await writeFile(
      path.join(stateDir, `${queuedJobId}.json`),
      JSON.stringify({
        jobId: queuedJobId,
        requestId: queuedRequestId,
        requestHash: hash(queuedPrompt),
        status: "queued",
        answer: null,
        error: null,
        threadId: null,
        createdAt: timestamp + 1,
        startedAt: null,
        finishedAt: null,
        updatedAt: timestamp + 1
      })
    );
    const runner = {
      async start() {
        throw new Error("should not start");
      },
      async cleanup(dir) {
        await rm(dir, { recursive: true, force: true });
      }
    };
    const manager = await createJobManager({ stateDir, runtimeDir, runner });
    const recoveredRunning = await manager.get({ requestId: runningRequestId });
    expect(recoveredRunning.status).toBe("interrupted");
    expect(recoveredRunning.errorCode).toBe("HOST_RESTARTED");
    const recoveredQueued = await manager.get({ requestId: queuedRequestId });
    expect(recoveredQueued.status).toBe("interrupted");
    expect(recoveredQueued.errorCode).toBe("HOST_RESTARTED");
    expect(existsSync(staleRunDir)).toBe(false);
    expect(existsSync(staleQueuedRunDir)).toBe(false);

    const reused = await manager.start({
      requestId: runningRequestId,
      prompt: runningPrompt,
      history: []
    });
    expect(reused.reused).toBe(true);
    expect(reused.status).toBe("interrupted");
    expect(reused.errorCode).toBe("HOST_RESTARTED");
  });

  test("reads projector serial from stateDir projector.env when process env is inherited stale", async () => {
    const harness = await createHarness();
    await writeFile(path.join(harness.stateDir, "projector.env"), "VOICE_CODEX_PROJECTOR_SERIAL=192.168.1.47:5555\n");
    const manager = await createJobManager({
      stateDir: harness.stateDir,
      runner: harness.runner,
      jobTimeoutMs: 5_000
    });
    const requestId = "file-serial-test";
    const prompt = "只做只读检查";
    const started = await manager.start({ requestId, prompt, history: [] });
    expect(started.status).toBe("running");
    await waitFor(async () => {
      const status = await manager.get({ requestId });
      return TERMINAL_STATUSES.has(status.status);
    });
    const result = await manager.get({ requestId });
    expect(result.status).toBe("succeeded");
    expect(harness.capturedSpawns[0].command.join(" ")).toContain("-s 192.168.1.47:5555");
  });
});
