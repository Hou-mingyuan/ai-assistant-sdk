import test from 'node:test'
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, rmdirSync, unlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

import { lintProductionConfig, parseConfigText } from './production-config-lint.mjs'

test('parseConfigText reads env, compose defaults, and yaml env values', () => {
  const env = parseConfigText(`
AI_ASSISTANT_ACCESS_TOKEN=secret
- AI_ASSISTANT_ALLOWED_ORIGINS=\${AI_ASSISTANT_ALLOWED_ORIGINS:-https://app.example.com}
- AI_ASSISTANT_API_KEY=\${AI_ASSISTANT_API_KEY:?required}
AI_ASSISTANT_MCP_SERVER_ENABLED: "true"
`)

  assert.equal(env.AI_ASSISTANT_ACCESS_TOKEN, 'secret')
  assert.equal(env.AI_ASSISTANT_ALLOWED_ORIGINS, 'https://app.example.com')
  assert.equal(env.AI_ASSISTANT_API_KEY, '<required>')
  assert.equal(env.AI_ASSISTANT_MCP_SERVER_ENABLED, 'true')
})

test('parseConfigText maps Helm chart secrets to production env keys', () => {
  const env = parseConfigText(`
secrets:
  apiKey: sk-real
  accessToken: client-token
  adminToken: admin-token
  runtimeConfigSecretKey: runtime-secret
env:
  AI_ASSISTANT_ALLOWED_ORIGINS: "https://app.example.com"
`)

  assert.equal(env.AI_ASSISTANT_API_KEY, 'sk-real')
  assert.equal(env.AI_ASSISTANT_ACCESS_TOKEN, 'client-token')
  assert.equal(env.AI_ASSISTANT_ADMIN_TOKEN, 'admin-token')
  assert.equal(env.AI_ASSISTANT_RUNTIME_CONFIG_SECRET_KEY, 'runtime-secret')
  assert.equal(env.AI_ASSISTANT_ALLOWED_ORIGINS, 'https://app.example.com')
})

test('lintProductionConfig reports high-severity public exposure risks', () => {
  const findings = lintProductionConfig(
    {
      AI_ASSISTANT_API_KEY: 'sk-real',
      AI_ASSISTANT_ACCESS_TOKEN: '',
      AI_ASSISTANT_ALLOWED_ORIGINS: '*',
      AI_ASSISTANT_ALLOW_QUERY_TOKEN_AUTH: 'true',
      AI_ASSISTANT_URL_FETCH_SSRF_PROTECTION: 'false',
    },
    { file: 'prod.env' },
  )

  assert.deepEqual(
    findings.filter((f) => f.severity === 'high').map((f) => f.rule),
    [
      'missing-access-token',
      'wide-open-cors',
      'query-token-auth',
      'ssrf-protection-disabled',
    ],
  )
})

test('lintProductionConfig downgrades template high findings to warnings', () => {
  const findings = lintProductionConfig(
    {
      AI_ASSISTANT_API_KEY: 'sk-your-key',
      AI_ASSISTANT_ACCESS_TOKEN: '',
      AI_ASSISTANT_ALLOWED_ORIGINS: '*',
    },
    { file: '.env.example', template: true },
  )

  assert.equal(findings.every((f) => f.severity !== 'high'), true)
  assert.deepEqual(
    findings.map((f) => f.rule),
    ['missing-api-key', 'missing-access-token', 'wide-open-cors'],
  )
})

test('lintProductionConfig accepts required compose variables as production-safe', () => {
  const env = parseConfigText(`
- AI_ASSISTANT_API_KEY=\${AI_ASSISTANT_API_KEY:?AI_ASSISTANT_API_KEY is required}
- AI_ASSISTANT_ACCESS_TOKEN=\${AI_ASSISTANT_ACCESS_TOKEN:?required}
- AI_ASSISTANT_ALLOWED_ORIGINS=\${AI_ASSISTANT_ALLOWED_ORIGINS:?required}
- AI_ASSISTANT_ALLOW_QUERY_TOKEN_AUTH=false
- AI_ASSISTANT_URL_FETCH_SSRF_PROTECTION=true
- MANAGEMENT_INFO_ENV_ENABLED=false
`)

  assert.deepEqual(lintProductionConfig(env, { file: 'docker-compose.prod.yml' }), [])
})

test('lintProductionConfig warns when high-risk management surfaces are enabled', () => {
  const findings = lintProductionConfig(
    {
      AI_ASSISTANT_API_KEY: 'sk-real',
      AI_ASSISTANT_ACCESS_TOKEN: 'token',
      AI_ASSISTANT_ALLOWED_ORIGINS: 'https://app.example.com',
      AI_ASSISTANT_ADMIN_ENABLED: 'true',
      AI_ASSISTANT_MCP_SERVER_ENABLED: 'true',
      AI_ASSISTANT_CONNECTOR_MANAGEMENT_ENABLED: 'true',
      AI_ASSISTANT_ADMIN_TOKEN: '',
    },
    { file: 'prod.env' },
  )

  assert.deepEqual(
    findings.map((f) => f.rule),
    ['admin-token-fallback', 'mcp-enabled', 'connector-management-enabled'],
  )
  assert.equal(findings.every((f) => f.severity === 'warn'), true)
})

const baselineBrowserConfig = Object.freeze({
  AI_ASSISTANT_API_KEY: '',
  AI_ASSISTANT_ACCESS_TOKEN: 'synthetic-host-access-token',
  AI_ASSISTANT_ALLOWED_ORIGINS: 'https://app.example.test',
  AI_ASSISTANT_URL_FETCH_SSRF_PROTECTION: 'true',
})

test('only an explicitly selected browser source accepts an empty backend model key', () => {
  assert.deepEqual(
    lintProductionConfig(baselineBrowserConfig).map((finding) => finding.rule),
    ['missing-api-key'],
  )
  assert.deepEqual(
    lintProductionConfig({ ...baselineBrowserConfig, AI_ASSISTANT_API_KEY: '  ' }, {
      modelSource: 'browser',
    }),
    [],
  )

  for (const modelSource of ['server', 'browser']) {
    const findings = lintProductionConfig(
      { ...baselineBrowserConfig, AI_ASSISTANT_API_KEY: ' sk-your-key ' },
      { modelSource },
    )
    assert.deepEqual(
      findings.map(({ severity, rule }) => [severity, rule]),
      [['high', 'missing-api-key']],
    )
  }

  assert.throws(
    () => lintProductionConfig(baselineBrowserConfig, { modelSource: 'typo' }),
    /model source/i,
  )
})

test('browser source preserves all findings except the empty backend key', () => {
  const risky = {
    ...baselineBrowserConfig,
    AI_ASSISTANT_ACCESS_TOKEN: 'change-me',
    AI_ASSISTANT_ALLOWED_ORIGINS: '*',
    AI_ASSISTANT_ALLOW_QUERY_TOKEN_AUTH: 'true',
    AI_ASSISTANT_ALLOW_CLIENT_SYSTEM_PROMPT: 'true',
    AI_ASSISTANT_URL_FETCH_SSRF_PROTECTION: 'false',
    AI_ASSISTANT_ADMIN_ENABLED: 'true',
    AI_ASSISTANT_MCP_SERVER_ENABLED: 'true',
    AI_ASSISTANT_CONNECTOR_MANAGEMENT_ENABLED: 'true',
    AI_ASSISTANT_WEBSOCKET_ENABLED: 'true',
    AI_ASSISTANT_HEADLESS_FETCH_ENABLED: 'true',
    MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE: 'health,env',
    MANAGEMENT_INFO_ENV_ENABLED: 'true',
  }
  const defaultFindings = lintProductionConfig(risky)
  const browserFindings = lintProductionConfig(risky, { modelSource: 'browser' })
  assert.deepEqual(
    browserFindings,
    defaultFindings.filter(({ rule }) => rule !== 'missing-api-key'),
  )
  assert.deepEqual(
    browserFindings.filter(({ severity }) => severity === 'high').map(({ rule }) => rule),
    [
      'missing-access-token',
      'wide-open-cors',
      'query-token-auth',
      'ssrf-protection-disabled',
      'admin-without-token',
      'mcp-enabled',
      'connector-management-enabled',
      'websocket-enabled',
      'sensitive-actuator-exposure',
    ],
  )
})

test('CLI validates model source and reports the boundary of browser static checks', () => {
  const dir = mkdtempSync(path.join(tmpdir(), 'assistant-model-source-'))
  const file = path.join(dir, 'synthetic.env')
  const cli = fileURLToPath(new URL('./production-config-lint.mjs', import.meta.url))
  const run = (...args) =>
    spawnSync(process.execPath, [cli, '--file', file, '--strict', ...args], {
      encoding: 'utf8',
    })
  try {
    writeFileSync(
      file,
      Object.entries(baselineBrowserConfig)
        .map(([key, value]) => `${key}=${value}`)
        .join('\n'),
    )

    for (const args of [[], ['--model-source', 'server']]) {
      const checked = run(...args)
      assert.equal(checked.status, 1)
      assert.match(checked.stdout, /missing-api-key/)
    }

    const safe = run('--model-source', 'browser')
    assert.equal(safe.status, 0)
    assert.match(safe.stdout, /static check only/i)
    assert.match(safe.stdout, /production readiness are not verified/i)
    assert.doesNotMatch(safe.stdout, /missing-api-key|synthetic-host-access-token/)

    const partial = run('--model-source', 'browser', '--file', path.join(dir, 'missing.env'))
    assert.equal(partial.status, 2)
    assert.match(partial.stderr, /requested --file is missing/i)
    assert.doesNotMatch(partial.stdout, /no issues found|findings/)

    for (const args of [
      ['--model-source'],
      ['--model-source', 'typo'],
      ['--model-source=browser'],
      ['--model-source', 'browser', '--model-source', 'server'],
    ]) {
      const invalid = run(...args)
      assert.equal(invalid.status, 2)
      assert.match(invalid.stderr, /--model-source/)
      assert.doesNotMatch(invalid.stdout, /no issues found|findings/)
    }

    writeFileSync(file, 'AI_ASSISTANT_API_KEY=\n')
    const risky = run('--model-source', 'browser')
    assert.equal(risky.status, 1)
    assert.match(risky.stdout, /missing-access-token/)
    assert.match(risky.stdout, /wide-open-cors/)
    assert.doesNotMatch(risky.stdout, /missing-api-key/)

    unlinkSync(file)
    const absent = run('--model-source', 'browser')
    assert.equal(absent.status, 2)
    assert.match(absent.stderr, /no configuration file was checked/i)
    assert.doesNotMatch(absent.stdout, /no issues found/)
  } finally {
    if (existsSync(file)) unlinkSync(file)
    rmdirSync(dir)
  }
})
