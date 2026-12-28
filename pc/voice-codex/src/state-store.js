import { mkdir, readFile, readdir, rename, unlink, writeFile } from "node:fs/promises";
import path from "node:path";

const SAFE_ID = /^[A-Za-z0-9_-]{1,64}$/;
const VALID_STATUSES = new Set([
  "queued",
  "running",
  "succeeded",
  "failed",
  "cancelled",
  "timed_out",
  "interrupted"
]);

function normalizeError(error) {
  if (!error || typeof error !== "object") {
    return null;
  }
  const code = typeof error.code === "string" ? error.code : "UNKNOWN_ERROR";
  const message = typeof error.message === "string" ? error.message : "";
  return { code, message };
}

function serializeRecord(record) {
  return {
    jobId: record.jobId,
    requestId: record.requestId,
    requestHash: record.requestHash ?? null,
    status: record.status,
    answer: record.answer ?? null,
    error: normalizeError(record.error),
    threadId: record.threadId ?? null,
    createdAt: record.createdAt,
    startedAt: record.startedAt,
    finishedAt: record.finishedAt ?? null,
    updatedAt: record.updatedAt
  };
}

function normalizeLoadedRecord(value, expectedJobId, now) {
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    return null;
  }
  const jobId = value.jobId;
  if (jobId !== expectedJobId || !SAFE_ID.test(jobId)) {
    return null;
  }
  if (!VALID_STATUSES.has(value.status)) {
    return null;
  }
  const createdAt = Number.isFinite(value.createdAt) ? value.createdAt : now;
  const startedAt = Number.isFinite(value.startedAt) ? value.startedAt : createdAt;
  let status = value.status;
  let error = normalizeError(value.error);
  let finishedAt = Number.isFinite(value.finishedAt) ? value.finishedAt : null;
  let updatedAt = Number.isFinite(value.updatedAt) ? value.updatedAt : now;
  let changed = false;
  if (status === "running" || status === "queued") {
    status = "interrupted";
    error = {
      code: "HOST_RESTARTED",
      message: "Magpie plugin host restarted before this task finished"
    };
    finishedAt = now;
    updatedAt = now;
    changed = true;
  }
  return {
    changed,
    record: {
      jobId,
      requestId: typeof value.requestId === "string" && value.requestId.length > 0 ? value.requestId : jobId,
      requestHash: typeof value.requestHash === "string" ? value.requestHash : null,
      status,
      answer:
        typeof value.answer === "string"
          ? value.answer
          : typeof value.text === "string"
            ? value.text
            : null,
      error,
      threadId: typeof value.threadId === "string" && value.threadId.length > 0 ? value.threadId : null,
      createdAt,
      startedAt,
      finishedAt,
      updatedAt
    }
  };
}

export function createStateStore(options) {
  const dir = options.dir;
  const now = options.now ?? Date.now;
  const retentionMs = options.retentionMs ?? 7 * 24 * 60 * 60 * 1000;
  const maxStoredJobs = options.maxStoredJobs ?? 200;
  if (!dir) {
    throw new TypeError("state store dir is required");
  }

  const filePath = (jobId) => path.join(dir, `${jobId}.json`);

  async function save(record) {
    await mkdir(dir, { recursive: true });
    const target = filePath(record.jobId);
    const temporary = `${target}.${process.pid}.${Date.now()}.tmp`;
    const contents = `${JSON.stringify(serializeRecord(record), null, 2)}\n`;
    await writeFile(temporary, contents, { encoding: "utf8", mode: 0o600 });
    try {
      await rename(temporary, target);
    } catch {
      await unlink(target).catch(() => {});
      await rename(temporary, target).catch(async (error) => {
        await unlink(temporary).catch(() => {});
        throw error;
      });
    }
  }

  async function loadAll() {
    await mkdir(dir, { recursive: true });
    const entries = await readdir(dir, { withFileTypes: true });
    const records = [];
    for (const entry of entries) {
      if (!entry.isFile() || !entry.name.endsWith(".json")) {
        continue;
      }
      const jobId = entry.name.slice(0, -5);
      if (!SAFE_ID.test(jobId)) {
        continue;
      }
      try {
        const raw = await readFile(path.join(dir, entry.name), "utf8");
        const parsed = JSON.parse(raw);
        const normalized = normalizeLoadedRecord(parsed, jobId, now());
        if (!normalized) {
          continue;
        }
        if (normalized.changed) {
          await save(normalized.record);
        }
        records.push(normalized.record);
      } catch {
      }
    }
    return records;
  }

  async function prune(records) {
    const currentTime = now();
    const ordered = [...records].sort((left, right) => {
      const leftTime = left.finishedAt ?? left.updatedAt ?? left.createdAt;
      const rightTime = right.finishedAt ?? right.updatedAt ?? right.createdAt;
      return leftTime - rightTime;
    });
    const removed = new Set();
    const kept = [];
    for (const record of ordered) {
      const terminal = record.status !== "running";
      const timestamp = record.finishedAt ?? record.updatedAt ?? record.createdAt;
      const expired = terminal && currentTime - timestamp > retentionMs;
      const overflow = terminal && records.length - removed.size > maxStoredJobs;
      if (expired || overflow) {
        removed.add(record.jobId);
        await unlink(filePath(record.jobId)).catch(() => {});
      } else {
        kept.push(record);
      }
    }
    return { kept, removed: [...removed] };
  }

  return { save, loadAll, prune, dir };
}
