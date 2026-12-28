import { describe, expect, test } from "bun:test";
import { CodexJsonlAccumulator, parseCodexJsonl } from "../src/jsonl.js";

describe("Codex JSONL parser", () => {
  test("prefers the last final_answer and tolerates split chunks and CRLF", () => {
    const accumulator = new CodexJsonlAccumulator();
    const input = [
      JSON.stringify({ type: "thread.started", thread_id: "thread-1" }),
      JSON.stringify({
        type: "item.completed",
        item: { type: "agent_message", text: "中间说明", phase: "commentary" }
      }),
      JSON.stringify({
        type: "item.completed",
        item: { type: "agent_message", text: "最终答案", phase: "final_answer" }
      }),
      JSON.stringify({ type: "turn.completed", usage: { input_tokens: 1 } }),
      ""
    ].join("\r\n");
    for (let index = 0; index < input.length; index += 7) {
      accumulator.feed(input.slice(index, index + 7));
    }
    const result = accumulator.finish();
    expect(result.threadId).toBe("thread-1");
    expect(result.lastAgentText).toBe("最终答案");
    expect(result.finalAgentText).toBe("最终答案");
    expect(result.resultText).toBe("最终答案");
    expect(result.turnCompleted).toBe(true);
    expect(result.turnFailed).toBeNull();
  });

  test("falls back to the last agent message without a final phase", () => {
    const result = parseCodexJsonl(
      [
        JSON.stringify({
          type: "item.completed",
          item: { type: "agent_message", text: "第一条", phase: "commentary" }
        }),
        JSON.stringify({
          type: "item.completed",
          item: { type: "agent_message", text: "最后一条", phase: "partial_answer" }
        }),
        JSON.stringify({ type: "turn.completed" })
      ].join("\n")
    );
    expect(result.finalAgentText).toBeNull();
    expect(result.resultText).toBe("最后一条");
  });

  test("keeps transient errors non-terminal and records turn.failed", () => {
    const transient = parseCodexJsonl(
      [
        JSON.stringify({ type: "error", error: { message: "retrying" } }),
        JSON.stringify({
          type: "item.completed",
          item: { type: "agent_message", text: "恢复成功", phase: "final_answer" }
        }),
        JSON.stringify({ type: "turn.completed" })
      ].join("\n")
    );
    expect(transient.lastError).toBe("retrying");
    expect(transient.turnFailed).toBeNull();
    expect(transient.resultText).toBe("恢复成功");

    const failed = parseCodexJsonl(
      JSON.stringify({ type: "turn.failed", error: { message: "模型不可用" } })
    );
    expect(failed.turnFailed).toBe("模型不可用");
    expect(failed.resultText).toBeNull();
  });

  test("ignores invalid and oversized lines without losing later events", () => {
    const accumulator = new CodexJsonlAccumulator({ maxLineLength: 64 });
    accumulator.feed(`${"x".repeat(100)}\n`);
    accumulator.feed("not-json\n");
    accumulator.feed(`${JSON.stringify({ type: "thread.started", thread_id: "thread-2" })}\n`);
    const result = accumulator.finish();
    expect(result.threadId).toBe("thread-2");
    expect(result.oversizedLines).toBe(1);
    expect(result.invalidLines).toBe(1);
  });
});
