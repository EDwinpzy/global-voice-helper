const DEFAULT_MAX_LINE_LENGTH = 1_000_000;

function extractErrorMessage(value) {
  if (typeof value === "string") {
    return value;
  }
  if (!value || typeof value !== "object") {
    return null;
  }
  for (const key of ["message", "error", "detail"]) {
    const nested = value[key];
    if (typeof nested === "string" && nested.length > 0) {
      return nested;
    }
    if (nested && typeof nested === "object") {
      const extracted = extractErrorMessage(nested);
      if (extracted) {
        return extracted;
      }
    }
  }
  return null;
}

export class CodexJsonlAccumulator {
  #buffer = "";
  #discarding = false;
  #maxLineLength;
  #threadId = null;
  #lastAgentText = null;
  #finalAgentText = null;
  #turnCompleted = false;
  #turnFailed = null;
  #lastError = null;
  #invalidLines = 0;
  #oversizedLines = 0;

  constructor(options = {}) {
    const maxLineLength = options.maxLineLength ?? DEFAULT_MAX_LINE_LENGTH;
    if (!Number.isInteger(maxLineLength) || maxLineLength < 1) {
      throw new TypeError("maxLineLength must be a positive integer");
    }
    this.#maxLineLength = maxLineLength;
  }

  feed(chunk) {
    let text = String(chunk ?? "");
    if (text.length === 0) {
      return;
    }
    if (this.#discarding) {
      const newline = text.indexOf("\n");
      if (newline === -1) {
        return;
      }
      this.#discarding = false;
      this.#oversizedLines += 1;
      text = text.slice(newline + 1);
      if (text.length === 0) {
        return;
      }
    }
    this.#buffer += text;
    while (true) {
      const newline = this.#buffer.indexOf("\n");
      if (newline === -1) {
        if (this.#buffer.length > this.#maxLineLength) {
          this.#buffer = "";
          this.#discarding = true;
        }
        return;
      }
      const line = this.#buffer.slice(0, newline);
      this.#buffer = this.#buffer.slice(newline + 1);
      if (line.length > this.#maxLineLength) {
        this.#oversizedLines += 1;
      } else {
        this.#acceptLine(line);
      }
    }
  }

  finish() {
    if (this.#discarding) {
      this.#oversizedLines += 1;
    } else if (this.#buffer.length > 0) {
      if (this.#buffer.length > this.#maxLineLength) {
        this.#oversizedLines += 1;
      } else {
        this.#acceptLine(this.#buffer);
      }
    }
    this.#buffer = "";
    this.#discarding = false;
    return this.snapshot();
  }

  snapshot() {
    return {
      threadId: this.#threadId,
      lastAgentText: this.#lastAgentText,
      finalAgentText: this.#finalAgentText,
      resultText: this.#finalAgentText ?? this.#lastAgentText,
      turnCompleted: this.#turnCompleted,
      turnFailed: this.#turnFailed,
      lastError: this.#lastError,
      invalidLines: this.#invalidLines,
      oversizedLines: this.#oversizedLines
    };
  }

  #acceptLine(rawLine) {
    const line = rawLine.replace(/\r$/, "").trim();
    if (line.length === 0) {
      return;
    }
    let event;
    try {
      event = JSON.parse(line);
    } catch {
      this.#invalidLines += 1;
      return;
    }
    if (!event || typeof event !== "object" || Array.isArray(event)) {
      this.#invalidLines += 1;
      return;
    }
    this.#acceptEvent(event);
  }

  #acceptEvent(event) {
    const type = event.type;
    if (type === "thread.started") {
      const threadId = event.thread_id ?? event.threadId;
      if (typeof threadId === "string" && threadId.length > 0) {
        this.#threadId = threadId;
      }
      return;
    }
    if (type === "item.completed") {
      const item = event.item;
      if (item?.type === "agent_message" && typeof item.text === "string" && item.text.length > 0) {
        this.#lastAgentText = item.text;
        if (item.phase === "final_answer") {
          this.#finalAgentText = item.text;
        }
      } else if (item?.type === "error") {
        this.#lastError = extractErrorMessage(item) ?? "Codex item reported an error";
      }
      return;
    }
    if (type === "turn.completed") {
      this.#turnCompleted = true;
      return;
    }
    if (type === "turn.failed") {
      this.#turnFailed = extractErrorMessage(event.error ?? event.message ?? event) ?? "Codex turn failed";
      return;
    }
    if (type === "error") {
      this.#lastError = extractErrorMessage(event.error ?? event.message ?? event) ?? "Codex reported an error";
      return;
    }
    if (type === "agent_message" && typeof event.text === "string" && event.text.length > 0) {
      this.#lastAgentText = event.text;
    }
  }
}

export function parseCodexJsonl(text, options = {}) {
  const accumulator = new CodexJsonlAccumulator(options);
  accumulator.feed(text);
  return accumulator.finish();
}
