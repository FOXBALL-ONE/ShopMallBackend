import { readdirSync } from 'node:fs'

// 让 Node 的测试运行器可以直接以 tests/ 目录为入口。
const directory = new URL('./', import.meta.url)
for (const file of readdirSync(directory).sort()) {
  if (file.endsWith('.test.mjs')) {
    await import(new URL(encodeURIComponent(file), directory))
  }
}
