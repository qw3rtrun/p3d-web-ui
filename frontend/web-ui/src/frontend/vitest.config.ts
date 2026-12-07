import vue from '@vitejs/plugin-vue'
import {defineConfig} from 'vitest/config'

// Separate from vite.config.ts on purpose: the production build has no notion of a test
// environment, and vitest's own config type (not vite's) is what `test` below needs. The vue plugin
// is here because a test that mounts an island has to import a .vue file, which nothing else would
// transform.
//
// `node` stays the default - most of what is under test is pure (client.ts's stream pooling,
// storage.ts's matching rule) - and a file that mounts a component asks for a DOM itself with a
// `@vitest-environment happy-dom` docblock, so the heavier environment is paid for per file.
export default defineConfig({
    plugins: [vue()],
    test: {
        environment: 'node',
    },
})
