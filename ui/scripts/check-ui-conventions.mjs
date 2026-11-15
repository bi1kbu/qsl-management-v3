import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'

const violations = []
let tables = 0

function checkDirectory(directory) {
    for (const entry of readdirSync(directory, { withFileTypes: true })) {
        const path = join(directory, entry.name)
        if (entry.isDirectory()) {
            checkDirectory(path)
        } else if (entry.name.endsWith('.vue')) {
            const source = readFileSync(path, 'utf8')
            for (const match of source.matchAll(/<table\b[^>]*>/g)) {
                tables++
                const classes = match[0].match(/\bclass="([^"]*)"/)?.[1].split(/\s+/) ?? []
                if (!classes.includes('qsl-data-table')) {
                    const line = source.slice(0, match.index).split('\n').length
                    violations.push(`${path}:${line} 表格须使用公共 qsl-data-table 样式`)
                }
            }
        }
    }
}

checkDirectory('src')
if (violations.length) {
    process.stderr.write(violations.join('\n') + '\n')
    process.exitCode = 1
} else {
    process.stdout.write(`PASS: ${tables} 个业务表格已接入公共样式。\n`)
}
