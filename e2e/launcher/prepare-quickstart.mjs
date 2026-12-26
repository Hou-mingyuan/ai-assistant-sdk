// Copy the README example into a new directory, without a workspace link.
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { copyFileSync, mkdirSync, readFileSync, realpathSync, writeFileSync } from 'node:fs'
import { join, resolve } from 'node:path'

const consumer = realpathSync(process.argv[2])
const target = resolve(process.argv[3])
const readJSON = (file) => JSON.parse(readFileSync(file, 'utf8'))
const readme = readFileSync('README.md', 'utf8').replaceAll('\r\n', '\n')
const snippet = /### 等用户需要时再打开[\s\S]*?```vue\n([\s\S]*?)\n```/.exec(readme)?.[1]
assert.ok(snippet?.includes('createAssistantLauncher('), 'Missing launcher example')
const sdk = readJSON(join(consumer, 'node_modules/@ai-assistant/vue/package.json'))
const name = 'ai-assistant-vue-' + sdk.version + '.tgz'
const archive = join(consumer, name)
const lock = readJSON(join(consumer, 'playground/package-lock.json'))
assert.equal(
    lock.packages['node_modules/@ai-assistant/vue'].integrity,
    'sha512-' + createHash('sha512').update(readFileSync(archive)).digest('base64'),
)
const versionOf = (key) => {
    const version = lock.packages['node_modules/' + key].version
    assert.match(version, /^\d+\.\d+\.\d+$/)
    return version
}
const devDependencies = Object.fromEntries(
    ['@types/node', '@vitejs/plugin-vue', 'typescript', 'vite', 'vue-tsc'].map((key) => [
        key,
        versionOf(key),
    ]),
)
const manifest = {
    name: 'assistant-first-question',
    private: true,
    version: sdk.version,
    type: 'module',
    scripts: {
        dev: 'vite --host 127.0.0.1',
        typecheck: 'vue-tsc --noEmit',
        build: 'vite build --manifest',
    },
    dependencies: { '@ai-assistant/vue': 'file:./' + name, vue: versionOf('vue') },
    devDependencies,
}
mkdirSync(target)
mkdirSync(join(target, 'src'))
const write = (path, text) => writeFileSync(join(target, path), text + '\n', { flag: 'wx' })
write('package.json', JSON.stringify(manifest, null, 2))
// Seed npm with integrity-pinned records from the same consumer build. Running
// npm install --package-lock-only prunes the Playground test-only dependencies.
lock.name = manifest.name
lock.version = sdk.version
lock.packages[''] = {
    name: manifest.name,
    version: sdk.version,
    dependencies: manifest.dependencies,
    devDependencies,
}
lock.packages['node_modules/@ai-assistant/vue'].resolved = 'file:' + name
write('package-lock.json', JSON.stringify(lock, null, 2))
write('src/App.vue', snippet)
write(
    'src/main.ts',
    "import {createApp} from 'vue'\nimport App from './App.vue'\n\ncreateApp(App).mount('#app')",
)
write(
    'tsconfig.json',
    JSON.stringify(
        {
            compilerOptions: {
                target: 'ES2022',
                lib: ['ES2022', 'DOM', 'DOM.Iterable'],
                module: 'ESNext',
                moduleResolution: 'Bundler',
                types: ['vite/client', 'node'],
                strict: true,
                skipLibCheck: false,
                noEmit: true,
                noUncheckedSideEffectImports: true,
                isolatedModules: true,
                noUnusedLocals: true,
                noUnusedParameters: true,
            },
            include: ['src/**/*.ts', 'src/**/*.vue', 'vite.config.ts'],
        },
        null,
        2,
    ),
)
write(
    'vite.config.ts',
    `import {defineConfig} from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins:[vue()],
  server:{proxy:{'/ai-assistant':'http://127.0.0.1:8080'}},
  build:{rollupOptions:{external:['mermaid']}}
})`,
)
for (const file of ['index.html', 'README.md'])
    copyFileSync(new URL('./quickstart/' + file, import.meta.url), join(target, file))
copyFileSync(archive, join(target, name))
console.log(
    JSON.stringify({
        sdk: sdk.version,
        readmeVueSha256: createHash('sha256')
            .update(snippet + '\n')
            .digest('hex'),
        archiveSha256: createHash('sha256').update(readFileSync(archive)).digest('hex'),
    }),
)
