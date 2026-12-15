#!/usr/bin/env node
/**
 * Build the UI package tarball, install it into a temporary consumer project,
 * and check runtime resolution and strict TypeScript from that consumer.
 */
import fs from "node:fs";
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
    "@ai-assistant/vue/form-fill",
    "@ai-assistant/vue/plugin",
    "@ai-assistant/vue/wc",
    "@ai-assistant/vue/dist/style.css",
];

export function buildConsumerProbe(packageName) {
    const imports = [
        packageName,
        `${packageName}/core`,
        `${packageName}/form-fill`,
        `${packageName}/plugin`,
        `${packageName}/wc`,
        `${packageName}/dist/style.css`,
    ];
    return [
        "import { createRequire } from 'node:module';",
        "const require = createRequire(import.meta.url);",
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
import { postChat, type ChatPayload } from '${packageName}';
import { streamChat, type ChatResult } from '${packageName}/core';
import { searchKnowledge, type KnowledgeSearchPayload } from '${packageName}';
import { answerKnowledge, type KnowledgeAnswerPayload } from '${packageName}';
import { answerKnowledge as answerCore, type KnowledgeAnswerResult } from '${packageName}/core';
import { getKnowledgeIngestion, type KnowledgeIngestionJob } from '${packageName}/core';
import { parseFormData } from '${packageName}/form-fill';
import { aiAssistantPlugin } from '${packageName}/plugin';
import { registerAiAssistant } from '${packageName}/wc';
import '${packageName}/dist/style.css';

const chat: ChatPayload = { text: '你好', action: 'chat' };
const reply: Promise<ChatResult> = postChat('/ai-assistant', chat);
streamChat('/ai-assistant', chat);
parseFormData('地区：上海');
aiAssistantPlugin({ baseUrl: '/ai-assistant' });
registerAiAssistant();
const payload: KnowledgeSearchPayload = { query: '上海住宿', asOf: '2025-07-01' };
searchKnowledge('/ai-assistant', payload);
const question: KnowledgeAnswerPayload = { question: '上海住宿标准', asOf:'2025-07-01' };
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
