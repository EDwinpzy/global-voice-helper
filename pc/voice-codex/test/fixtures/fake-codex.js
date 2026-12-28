import { mkdir, readFile, writeFile } from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";

const fixturePath = fileURLToPath(import.meta.url);
const rawArgs = process.argv.slice(2);

function emit(event) {
  process.stdout.write(`${JSON.stringify(event)}\n`);
}

function sleep(milliseconds) {
  return new Promise((resolve) => setTimeout(resolve, milliseconds));
}

if (rawArgs[0] === "child") {
  const markerDir = rawArgs[1];
  await mkdir(markerDir, { recursive: true });
  await writeFile(path.join(markerDir, "child.pid"), String(process.pid));
  const grandchild = Bun.spawn([process.execPath, fixturePath, "grandchild", markerDir], {
    stdin: "ignore",
    stdout: "ignore",
    stderr: "ignore",
    windowsHide: true
  });
  await writeFile(path.join(markerDir, "grandchild.pid"), String(grandchild.pid));
  await Bun.sleep(86_400_000);
}

if (rawArgs[0] === "grandchild") {
  const markerDir = rawArgs[1];
  await mkdir(markerDir, { recursive: true });
  await writeFile(path.join(markerDir, "grandchild.pid"), String(process.pid));
  await Bun.sleep(86_400_000);
}

let markerDir = null;
const codexArgs = [];
for (let index = 0; index < rawArgs.length; index += 1) {
  if (rawArgs[index] === "--marker-dir") {
    markerDir = rawArgs[index + 1];
    index += 1;
    continue;
  }
  codexArgs.push(rawArgs[index]);
}

if (markerDir) {
  await mkdir(markerDir, { recursive: true });
  const codexHome = process.env.CODEX_HOME ?? "";
  const configPath = codexHome ? path.join(codexHome, "config.toml") : "";
  let config = null;
  try {
    config = configPath ? await readFile(configPath, "utf8") : null;
  } catch {
    config = null;
  }
  const modelIndex = codexArgs.indexOf("-m");
  const sandboxIndex = codexArgs.indexOf("--sandbox");
  await writeFile(
    path.join(markerDir, "metadata.json"),
    JSON.stringify(
      {
        pid: process.pid,
        cwd: process.cwd(),
        codexArgs: codexArgs.map((value, index) =>
          index === codexArgs.length - 1 ? "<prompt>" : value
        ),
        model: modelIndex >= 0 ? codexArgs[modelIndex + 1] : null,
        sandbox: sandboxIndex >= 0 ? codexArgs[sandboxIndex + 1] : null,
        codexHome,
        config,
        envKeys: Object.keys(process.env).sort(),
        hasOpenAiApiKey: Object.hasOwn(process.env, "OPENAI_API_KEY"),
        hasTestSecret: Object.hasOwn(process.env, "VOICE_CODEX_TEST_SECRET"),
        path: process.env.PATH ?? process.env.Path ?? ""
      },
      null,
      2
    )
  );
}

const prompt = codexArgs.at(-1) ?? "";
const modeMatch = prompt.match(/\[\[mode:([a-z-]+)\]\]/);
const mode = modeMatch?.[1] ?? "succeed";
const answerMatch = prompt.match(/\[\[answer:([^\]]+)\]\]/);
const answer = answerMatch?.[1] ?? "投影仪已打开哔哩哔哩。";

if (mode === "tree" || mode === "hang") {
  if (markerDir) {
    await writeFile(path.join(markerDir, "parent.pid"), String(process.pid));
    if (mode === "tree") {
      const child = Bun.spawn([process.execPath, fixturePath, "child", markerDir], {
        stdin: "ignore",
        stdout: "ignore",
        stderr: "ignore",
        windowsHide: true
      });
      await writeFile(path.join(markerDir, "child.pid"), String(child.pid));
    }
  }
  emit({ type: "thread.started", thread_id: `fake-${mode}-thread` });
  emit({ type: "turn.started" });
  await Bun.sleep(86_400_000);
}

emit({ type: "thread.started", thread_id: "fake-thread-1" });
emit({ type: "turn.started" });

if (mode === "succeed") {
  emit({
    type: "item.completed",
    item: { id: "item-1", type: "agent_message", text: "正在处理", phase: "commentary" }
  });
  emit({
    type: "item.completed",
    item: { id: "item-2", type: "agent_message", text: answer, phase: "final_answer" }
  });
  emit({ type: "turn.completed", usage: {} });
  process.exit(0);
}

if (mode === "chunked") {
  const finalEvent = `${JSON.stringify({
    type: "item.completed",
    item: { id: "item-2", type: "agent_message", text: answer, phase: "final_answer" }
  })}\n`;
  process.stdout.write(finalEvent.slice(0, 17));
  await sleep(10);
  process.stdout.write(finalEvent.slice(17, 49));
  await sleep(10);
  process.stdout.write(finalEvent.slice(49));
  process.stdout.write(`${JSON.stringify({ type: "turn.completed", usage: {} })}\n`);
  process.exit(0);
}

if (mode === "fallback") {
  emit({
    type: "item.completed",
    item: { id: "item-1", type: "agent_message", text: answer, phase: "commentary" }
  });
  emit({ type: "turn.completed", usage: {} });
  process.exit(0);
}

if (mode === "turnfail") {
  emit({ type: "turn.failed", error: { message: "模拟 Codex 失败" } });
  process.exit(1);
}

if (mode === "noresult") {
  emit({ type: "turn.completed", usage: {} });
  process.exit(0);
}

if (mode === "exitfail") {
  process.stderr.write("模拟 stderr 失败\n");
  process.exit(7);
}

emit({
  type: "item.completed",
  item: { id: "item-2", type: "agent_message", text: answer, phase: "final_answer" }
});
emit({ type: "turn.completed", usage: {} });
