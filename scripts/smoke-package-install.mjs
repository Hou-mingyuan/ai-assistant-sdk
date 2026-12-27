#!/usr/bin/env node
/**
 * Build the UI package tarball, install it into a temporary consumer project,
 * and check runtime resolution and strict TypeScript from that consumer.
 */
import fs from "node:fs";
import { createHash } from "node:crypto";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const modulePath = fileURLToPath(import.meta.url);
const isCli = process.argv[1] && path.resolve(process.argv[1]) === modulePath;
const root = path.resolve(path.dirname(modulePath), "..");
const packageDir = path.join(root, "ai-assistant-ui");

const EXPORTS = [
    "@ai-assistant/vue",
    "@ai-assistant/vue/core",
    "@ai-assistant/vue/launcher",
    "@ai-assistant/vue/controls",
    "@ai-assistant/vue/controls.css",
    "@ai-assistant/vue/form-fill",
    "@ai-assistant/vue/plugin",
    "@ai-assistant/vue/wc",
    "@ai-assistant/vue/dist/style.css",
];

export function buildConsumerProbe(packageName) {
    const imports = [
        packageName,
        `${packageName}/core`,
        `${packageName}/launcher`,
        `${packageName}/controls`,
        `${packageName}/controls.css`,
        `${packageName}/form-fill`,
        `${packageName}/plugin`,
        `${packageName}/wc`,
        `${packageName}/dist/style.css`,
    ];
    return [
        "import { createRequire } from 'node:module';",
        "const require = createRequire(import.meta.url);",
        `for (const entry of [await import('${packageName}/launcher'), require('${packageName}/launcher')]) {`,
        "  const launcher = entry.createAssistantLauncher({ locale: 'zh' });",
        "  if (await launcher.preload() || await launcher.open()) throw new Error('The launcher requires a browser document');",
        "  if (await launcher.openDraftWithStatus('Draft') !== 'unavailable') throw new Error('Expected an unavailable panel outside the browser');",
        "  if (await launcher.openKnowledgeDraftWithStatus('', {}) !== 'invalid') throw new Error('Expected an invalid draft');",
        "  launcher.destroy();",
        "}",
        `for (const controls of [await import('${packageName}/controls'), require('${packageName}/controls')]) {`,
        "  if (!controls.ColorThemeSwitcher || !controls.CommandPalette || typeof controls.useCommandPalette !== 'function') throw new Error('Missing host controls');",
        "}",
        "",
        ...imports.map(
            (specifier) => `console.log(import.meta.resolve('${specifier}'));`,
        ),
        ...imports.map(
            (specifier) => `console.log(require.resolve('${specifier}'));`,
        ),
        "",
    ].join("\n");
}

export function buildTypeProbe(packageName) {
    return `
/// <reference types="vite/client" />
import { postChat, useAiAssistant, type ChatPayload } from '${packageName}';
import { streamChat, useAiAssistant as useCore, type ChatResult } from '${packageName}/core';
import { createAssistantLauncher, type AssistantLauncher, type DraftStatus } from '${packageName}/launcher';
import { ColorThemeSwitcher, CommandPalette, useCommandPalette } from '${packageName}/controls';
import type { AiAssistantOptions } from '${packageName}/core';
import '${packageName}/controls.css';
import { searchKnowledge, type KnowledgeSearchPayload } from '${packageName}';
import { answerKnowledge, type KnowledgeAnswerPayload } from '${packageName}';
import { answerKnowledge as answerCore, type KnowledgeAnswerResult } from '${packageName}/core';
import { getKnowledgeIngestion, type KnowledgeIngestionJob } from '${packageName}/core';
import { parseFormData } from '${packageName}/form-fill';
import { aiAssistantPlugin } from '${packageName}/plugin';
import { registerAiAssistant } from '${packageName}/wc';
import '${packageName}/dist/style.css';

const chat: ChatPayload = { text: '你好', action: 'chat' };
useCommandPalette({ shouldHandleShortcut: event => !event.defaultPrevented });
// @ts-expect-error Shortcut handlers receive a keyboard event.
useCommandPalette({ shouldHandleShortcut: (event: number) => !!event });
const reply: Promise<ChatResult> = postChat('/ai-assistant', chat);
const account: AiAssistantOptions = { tenantId: 'east', scopeKey: 'login-1' };
const currentLauncher = createAssistantLauncher(account);
const launcher: AssistantLauncher = currentLauncher;
const draftSignal = new AbortController().signal;
const draftStatus: Promise<DraftStatus> = currentLauncher.openDraftWithStatus('请核对人数', draftSignal);
const scopedStatus: Promise<DraftStatus> = currentLauncher.openKnowledgeDraftWithStatus('本月的收入是多少？', {
  id: 'report', version: 2, sourceName: '月报', collection: 'finance'
}, draftSignal);
// @ts-expect-error Only an AbortSignal is allowed. A draft request never submits text.
currentLauncher.openDraftWithStatus('请核对人数', { send: true });
// @ts-expect-error An unversioned document cannot identify a draft target.
currentLauncher.openKnowledgeDraftWithStatus('收入', { id: 'report', sourceName: '月报' });
const warm: Promise<boolean> = launcher.preload();
const opened: Promise<boolean> = launcher.open();
const offered: Promise<boolean> = launcher.openDraft('请核对人数');
const scopedDraft: Promise<boolean> = launcher.openKnowledgeDraft('本月的收入是多少？', {
  id: 'report', version: 2, sourceName: '月报', collection: 'finance'
});
// @ts-expect-error A file name alone cannot lock a question to a version.
launcher.openKnowledgeDraft('本月的收入是多少？', { sourceName: '月报' });
// @ts-expect-error Only plain text can be proposed.
launcher.openDraft({ text: '请核对人数', send: true });
launcher.close();
launcher.destroy();
// @ts-expect-error Opening the widget never accepts a request payload or submits text.
launcher.open({ text: 'send automatically' });
const abortable: Promise<ChatResult> = postChat('/ai-assistant', chat, undefined, account.tenantId, new AbortController().signal);
const cancelMain: () => void = useAiAssistant().cancel;
const cancelCore: () => void = useCore().cancel;
const conversation = useCore({rememberChat: true});
conversation.chat('那上个月呢？', {separate: false});
conversation.stream('请精简上一个回答');
const latest: string | undefined = conversation.history.value.at(-1)?.answer;
conversation.clearConversation();
useAiAssistant({rememberChat:true}).stream('独立提问', {separate:true});
// @ts-expect-error History snapshots are not a caller-writable message array.
conversation.history.value.push({question:'fake',answer:'fake'});
// @ts-expect-error Host must use a boolean to enable local memory.
useCore({rememberChat:'yes'});
// @ts-expect-error Request cancellation accepts AbortSignal, not a boolean.
postChat('/ai-assistant', chat, undefined, 'east', true);
streamChat('/ai-assistant', chat);
parseFormData('地区：上海');
aiAssistantPlugin({ baseUrl: '/ai-assistant' });
registerAiAssistant();
const payload: KnowledgeSearchPayload = { query: '上海住宿', asOf: '2025-07-01' };
searchKnowledge('/ai-assistant', payload);
const question: KnowledgeAnswerPayload = { question: '上海住宿标准', asOf:'2025-07-01' };
const knowledge: AiAssistantOptions['knowledge'] = { collection: 'travel', scopeKey: 'session-1' };
// @ts-expect-error The host authenticates the user, never a widget option.
const spoofed: AiAssistantOptions['knowledge'] = { userId: 'other' };
const result:Promise<KnowledgeAnswerResult> = answerKnowledge('/ai-assistant',question);
answerCore('/ai-assistant',question).then(value=>value.claims?.[0]?.citations[0]?.quote);
// @ts-expect-error The host resolves identity.
answerCore('/ai-assistant', {question:'上海住宿标准', tenantId:'other'});
const job: Promise<KnowledgeIngestionJob> = getKnowledgeIngestion('/ai-assistant', 'example-id');
// @ts-expect-error The browser cannot select a trusted user in the request body.
const untrusted: KnowledgeSearchPayload = { query: '政策', userId: 'other' };
// @ts-expect-error Generated API types must not silently degrade to any.
const invalid: ChatPayload = { text: 42 };
`;
}

function run(command, args, cwd) {
    const result = spawnSync(command, args, {
        cwd,
        stdio: "inherit",
        shell: process.platform === "win32" && command === "npm",
    });
    if (result.error) {
        throw result.error;
    }
    if (result.status !== 0) {
        throw new Error(
            `${command} ${args.join(" ")} failed with exit code ${result.status}`,
        );
    }
}

function npm(args, cwd) {
    if (process.env.npm_execpath) {
        run(process.execPath, [process.env.npm_execpath, ...args], cwd);
    } else {
        run("npm", args, cwd);
    }
}

// Test a real copy outside the monorepo. Never copy local env files or reuse
// a workspace link, even when the local and published versions have the same name.
function checkPlayground(directory, tarballName) {
    const source = path.join(root, "ai-assistant-vue-playground");
    const target = path.join(directory, "playground");
    fs.mkdirSync(target);
    for (const name of ["src", "index.html", "tsconfig.json", "tsconfig.node.json",
        "vite.config.ts", "vitest.config.ts", "package-lock.json"]) {
        fs.cpSync(path.join(source, name), path.join(target, name), { recursive: true });
    }
    const pkg = JSON.parse(fs.readFileSync(path.join(source, "package.json"), "utf8"));
    pkg.dependencies["@ai-assistant/vue"] = "file:../" + tarballName;
    fs.writeFileSync(path.join(target, "package.json"), JSON.stringify(pkg));
    npm(["install", "--no-audit", "--no-fund", "--ignore-scripts"], target);
    const lock = JSON.parse(fs.readFileSync(path.join(target, "package-lock.json"), "utf8"));
    const dependency = lock.packages["node_modules/@ai-assistant/vue"];
    const expected = "sha512-" + createHash("sha512")
        .update(fs.readFileSync(path.join(directory, tarballName))).digest("base64");
    const installed = path.join(target, "node_modules/@ai-assistant/vue");
    if (dependency?.integrity !== expected || fs.realpathSync(installed) !== installed) {
        throw new Error("Playground did not install the current SDK tarball");
    }
    npm(["run", "typecheck"], target);
    npm(["test", "--", "--maxWorkers=2"], target);
    npm(["run", "build", "--", "--manifest"], target);
}

if (isCli) {
    const packageJson = JSON.parse(
        fs.readFileSync(path.join(packageDir, "package.json"), "utf8"),
    );
    const tarballName = `${packageJson.name.replace("@", "").replace("/", "-")}-${packageJson.version}.tgz`;
    const { packages } = JSON.parse(
        fs.readFileSync(path.join(packageDir, "package-lock.json"), "utf8"),
    );
    const devTools = ["vue", "typescript", "vite"].map(
        (name) => `${name}@${packages[`node_modules/${name}`].version}`,
    );

    const tempDir = fs.mkdtempSync(
        path.join(os.tmpdir(), "ai-assistant-package-smoke-"),
    );
    let keep = false;
    try {
        npm(["pack", "--pack-destination", tempDir], packageDir);
        // Install the example first, before the outer consumer can supply its
        // own devDependencies (such as @types/node) through parent resolution.
        if (process.argv.includes("--check-playground")) {
            checkPlayground(tempDir, tarballName);
        }
        fs.writeFileSync(
            path.join(tempDir, "package.json"),
            JSON.stringify({ private: true, type: "module" }),
        );
        npm(
            [
                "install",
                "--no-audit",
                "--no-fund",
                "--ignore-scripts",
                `./${tarballName}`,
                ...devTools,
                "@types/node@22",
            ],
            tempDir,
        );

        const probePath = path.join(tempDir, "probe.mjs");
        fs.writeFileSync(
            probePath,
            buildConsumerProbe(packageJson.name),
            "utf8",
        );
        run(process.execPath, ["probe.mjs"], tempDir);
        const hostProbe = path.join(tempDir, "host-scope.mjs");
        fs.copyFileSync(path.join(root, "e2e/host-scope.mjs"), hostProbe);
        run(process.execPath, [hostProbe], tempDir);

        fs.writeFileSync(
            path.join(tempDir, "probe.ts"),
            buildTypeProbe(packageJson.name),
        );
        run(
            process.execPath,
            [
                "node_modules/typescript/bin/tsc",
                "--noEmit",
                "--strict",
                "--skipLibCheck",
                "false",
                "--noUncheckedSideEffectImports",
                "--target",
                "ES2022",
                "--module",
                "ESNext",
                "--moduleResolution",
                "bundler",
                "probe.ts",
            ],
            tempDir,
        );

        if (process.argv.includes("--prepare-knowledge")) {
            const script = path.join(tempDir, "knowledge-package.mjs");
            fs.copyFileSync(path.join(root, "e2e/knowledge-package.mjs"), script);
            console.log(`ASSISTANT_TEST_KNOWLEDGE_SDK_SCRIPT=${script}`);
            keep = true;
        }
        console.log(
            `Package install smoke OK (${EXPORTS.length} exports resolved, strict types checked).`,
        );
    } finally {
        if (!keep) fs.rmSync(tempDir, { recursive: true, force: true });
    }
}
