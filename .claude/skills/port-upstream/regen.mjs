#!/usr/bin/env node
// Re-runs every golden generator of one oracle package (tools/README.md) with the command its own header gives,
// optionally after moving the package to a new version, then lists what this run changed.
//
//   node .claude/skills/port-upstream/regen.mjs render [--to 2.5.60] [--only fixtures,url-fixtures]
//   node .claude/skills/port-upstream/regen.mjs sdk    [--to 2.9.10] [--only wallet,platform]
//
// render: @ecency/render-helper in tools/render, runs tools/render/generate-*.mjs.
// sdk:    @ecency/sdk in tools, runs tools/golden/generate*.mjs (generate-wax.mjs last), each GOLDEN_MODULES
//         scratch install its header names made in a fresh temporary folder with the pinned SDK version.
//
// --to also moves the version literals the generators carry (version guards, header install lines, the version
// written into generated headers) and prints each line it moved. Run from the repository (or worktree) root; the
// script works on the current directory's checkout, wherever the script itself lives. Needs network: npm, and a few
// generators read public sources (generate.mjs public Hive nodes, generate-idna-tables.mjs the Ada source).
// Offline tool, never part of a build.
import { execFileSync, spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

const USAGE = 'usage: regen.mjs render|sdk [--to X.Y.Z] [--only name,name]'
const fail = (msg, code = 2) => { console.error(msg); process.exit(code) }
const args = process.argv.slice(2)
const kind = args.shift()
if (!['render', 'sdk'].includes(kind)) fail(USAGE)
let to, only
while (args.length) {
  const a = args.shift()
  if (a === '--to' && /^\d+\.\d+\.\d+$/.test(args[0] ?? '')) to = args.shift()
  else if (a === '--only' && args[0] && !args[0].startsWith('--')) only = args.shift().split(',').map((s) => s.trim()).filter(Boolean)
  else fail(`bad argument: ${a}\n${USAGE}`)
  if (only && only.length === 0) fail(`--only: no generator names\n${USAGE}`)
}
if (!existsSync('tools/README.md') || !existsSync('shared')) fail('run from the repository root')

const pkgName = kind === 'render' ? '@ecency/render-helper' : '@ecency/sdk'
const pkgDir = kind === 'render' ? 'tools/render' : 'tools'
const genDir = kind === 'render' ? 'tools/render' : 'tools/golden'
const pkgJsonPath = join(pkgDir, 'package.json')
const pkgJson = JSON.parse(readFileSync(pkgJsonPath, 'utf8'))
const before = pkgJson.dependencies[pkgName]
const bump = to !== undefined && to !== before
const sh = (cmd, cmdArgs, cwd = '.') => {
  const r = spawnSync(cmd, cmdArgs, { cwd, encoding: 'utf8' })
  return { ok: r.status === 0, out: `${r.stdout ?? ''}${r.stderr ?? ''}` }
}

const all = readdirSync(genDir).filter((f) => /^generate.*\.mjs$/.test(f)).sort()
let files = kind === 'sdk' ? [...all.filter((f) => f !== 'generate-wax.mjs'), 'generate-wax.mjs'] : all
const short = (f) => f.replace(/^generate-?|\.mjs$/g, '') || 'generate'
if (only) {
  const hit = (o, f) => o === f || o === short(f) || `${o}.mjs` === f
  const unknown = only.filter((o) => !files.some((f) => hit(o, f)))
  if (unknown.length) fail(`--only: no generator ${unknown.join(', ')} in ${genDir} (names: ${files.map(short).join(', ')})`)
  files = files.filter((f) => only.some((o) => hit(o, f)))
}

// What the working tree holds before the run, so the report shows only this run's changes.
const contentOf = () => {
  const out = new Map()
  const st = execFileSync('git', ['status', '--porcelain', '--untracked-files=all', '--', 'shared', pkgDir, genDir], { encoding: 'utf8' })
  for (const line of st.split('\n').filter(Boolean)) {
    const path = line.slice(3)
    out.set(path, existsSync(path) ? execFileSync('git', ['hash-object', path], { encoding: 'utf8' }).trim() : 'gone')
  }
  return out
}
const startState = contentOf()
// The Ada the committed URL tables were made with, read before a run rewrites them.
const idna = 'shared/src/commonMain/kotlin/com/ecency/core/render/url/IdnaTables.kt'
const madeWithAda = kind === 'render'
  ? (spawnSync('git', ['show', `HEAD:${idna}`], { encoding: 'utf8' }).stdout ?? '').match(/from Ada ([\d.]+)/)?.[1]
  : undefined

// 1. The package at the wanted version, lockfile included, and the generators' own version literals.
const originals = new Map() // every file the bump edits, put back when the install fails so the same command can run again
const created = [] // files the bump made that did not exist (a first lockfile): removed on rollback
const putBack = () => { for (const [p, src] of originals) writeFileSync(p, src); for (const p of created) rmSync(p, { force: true }) }
const rollBack = (why) => {
  try { putBack(); console.error(`${why}: ${[...originals.keys(), ...created].join(', ')} are back as they were before this run`) }
  catch (e) { console.error(`${why} AND the rollback failed (${e.message}): check ${[...originals.keys()].join(', ')} by hand`) }
}
const lockPath = join(pkgDir, 'package-lock.json')
if (bump) try {
  originals.set(pkgJsonPath, readFileSync(pkgJsonPath, 'utf8'))
  if (existsSync(lockPath)) originals.set(lockPath, readFileSync(lockPath, 'utf8')); else created.push(lockPath)
  pkgJson.dependencies[pkgName] = to
  writeFileSync(pkgJsonPath, `${JSON.stringify(pkgJson, null, 2)}\n`)
  console.log(`${pkgName} ${before} -> ${to} in ${pkgJsonPath}`)
  const esc = before.replace(/\./g, '\\.')
  // `@ecency/sdk@2.9.9` (install lines), `@ecency/sdk 2.9.9` (prose, generated headers), `'2.9.9'` (version guards)
  const literal = new RegExp(`(${pkgName.replace('/', '\\/')}[@ ])${esc}\\b|(['"\`])${esc}\\2`, 'g')
  const targets = readdirSync(genDir).filter((n) => n.endsWith('.mjs')).map((n) => join(genDir, n))
  for (const path of targets) {
    const src = readFileSync(path, 'utf8')
    const next = src.replace(literal, (m, pre, q) => (pre ? `${pre}${to}` : `${q}${to}${q}`))
    if (next === src) continue
    originals.set(path, src)
    writeFileSync(path, next)
    const a = src.split('\n'), b = next.split('\n')
    b.forEach((l, i) => { if (l !== a[i]) console.log(`moved ${path}:${i + 1}: ${l.trim().slice(0, 140)}`) })
  }
} catch (e) { rollBack(`moving the version failed (${e.message})`); fail('', 1) }
const install = bump
  ? sh('npm', ['install', '--prefix', pkgDir, '--no-audit', '--no-fund', '--loglevel=error'])
  : sh('npm', ['ci', '--prefix', pkgDir, '--no-audit', '--no-fund', '--loglevel=error'])
if (!install.ok) {
  if (bump) rollBack('install failed')
  fail(install.out, 1)
}
const version = pkgJson.dependencies[pkgName]

// 2. Each generator's command, read from its header comment.
const headerOf = (file) => {
  const out = []
  for (const l of readFileSync(file, 'utf8').split('\n')) {
    if (l.startsWith('//')) out.push(l.replace(/^\/\/\s?/, ''))
    else if (l.trim() && !l.startsWith('#!')) break
  }
  return out
}
const joinContinued = (lines) => {
  const out = []
  for (let i = 0; i < lines.length; i++) {
    let l = lines[i].trim()
    while (l.endsWith('\\') && i + 1 < lines.length) l = `${l.slice(0, -1).trim()} ${lines[++i].trim()}`
    out.push(l)
  }
  return out
}
let scratch
const scratchInstalls = new Map() // header's /tmp/<name> -> made scratch folder
const scratchFor = (tmpPath, installLine) => {
  if (scratchInstalls.has(tmpPath)) return scratchInstalls.get(tmpPath)
  scratch ??= mkdtempSync(join(tmpdir(), `regen-${kind}-`))
  const dir = join(scratch, tmpPath.split('/').pop())
  const pkgs = installLine.split(/\s+/).slice(4) // npm install --prefix <dir> <pkgs...>
    .map((p) => (p.startsWith(`${pkgName}@`) ? `${pkgName}@${version}` : p))
  const r = sh('npm', ['install', '--prefix', dir, '--no-audit', '--no-fund', '--loglevel=error', ...pkgs])
  if (!r.ok) throw new Error(`scratch install for ${tmpPath} failed:\n${r.out}`)
  scratchInstalls.set(tmpPath, dir)
  return dir
}
const commandOf = (file) => {
  const base = file.split('/').pop()
  const lines = joinContinued(headerOf(file))
  const usage = lines.find((l) => new RegExp(`\\bnode\\b.*${base.replace('.', '\\.')}`).test(l))
  if (!usage) return null
  const m = usage.match(/^(?:(\w+)=(\S+)\s+)?node\s+(?:--[\w-]+\s+)*(\S+)\s*(.*?)\s*(?:#.*)?$/)
  if (!m) return null
  const [, envName, envValue, script, rest] = m
  const env = {}
  if (envName) {
    const installLine = lines.find((l) => l.startsWith(`npm install --prefix ${envValue} `))
    if (!installLine) throw new Error(`no scratch install line for ${envValue} in its header`)
    env[envName] = scratchFor(envValue, installLine)
  }
  const fromRoot = script.startsWith('tools/') || script.startsWith('<native>/')
  const fix = (s) => s.replace(/<native>\//g, '')
  return { cwd: fromRoot ? '.' : genDir, script: fromRoot ? fix(script) : base, argv: rest ? fix(rest).split(/\s+/) : [], env }
}

// 3. Run them.
const failed = []
for (const f of files) {
  const file = join(genDir, f)
  let cmd
  try { cmd = commandOf(file) } catch (e) { failed.push(f); console.log(`FAIL  ${f}: ${e.message}`); continue }
  if (!cmd) { failed.push(f); console.log(`SKIP  ${f}: no usage line in its header, run it by hand`); continue }
  const r = spawnSync('node', ['--no-warnings', cmd.script, ...cmd.argv], { cwd: cmd.cwd, encoding: 'utf8', env: { ...process.env, ...cmd.env } })
  const output = `${r.stdout ?? ''}${r.stderr ?? ''}`.trim()
  const tail = output.split('\n').filter(Boolean).slice(-3).join('\n      ')
  // generate-wax.mjs exits 0 even when wax and the SDK disagree: that is a failure here, with its whole report
  if (r.status === 0 && f === 'generate-wax.mjs' && !output.includes('agree on every transaction')) {
    failed.push(f); console.log(`FAIL  ${f}: wax and the SDK vectors disagree\n${output}`)
  } else if (r.status === 0) console.log(`ok    ${f}${tail ? `\n      ${tail}` : ''}`)
  else { failed.push(f); console.log(`FAIL  ${f} (exit ${r.status})\n      ${tail}`) }
}
if (scratch) rmSync(scratch, { recursive: true, force: true })

// 4. What this run changed, and where the old version is still named.
const endState = contentOf()
const changed = [...endState].filter(([p, h]) => startState.get(p) !== h).map(([p]) => p)
  .concat([...startState.keys()].filter((p) => !endState.has(p))) // a file this run wrote back as committed
console.log(`\n${pkgName} ${version} on Node ${process.versions.node} (Ada ${process.versions.ada})`)
if (kind === 'render') {
  // Some render outputs come from Node itself, not the package: the URL and IDNA fixtures and the EmbedCase rows from
  // its URL parser (Ada), the card table's ranges from its regex Unicode data. They are kept as committed unless the
  // change is about them (#3731), so a diff there is Node's until shown otherwise.
  console.log(`Node-dependent outputs (committed from Ada ${madeWithAda ?? '?'}, this Node has Ada ${process.versions.ada}): ` +
    'url/UrlFixtures.kt, url/IdnaTables.kt, the EmbedCase rows of dom/SanitizeFixtures.kt and the ranges of CardAutolinkTable.kt. ' +
    'Url and Idna are Node only: git checkout -- <file>. SanitizeFixtures.kt and CardAutolinkTable.kt also carry the ' +
    `package's own output: keep their other changes and revert only the EmbedCase rows / ranges (git checkout -p -- <file>), unless ${pkgName}'s own change is about them.`)
}
console.log(changed.length ? `changed by this run:\n${changed.map((p) => `  ${p}`).join('\n')}` : 'changed by this run: nothing (the committed fixtures reproduce)')
if (bump) {
  const grep = spawnSync('git', ['grep', '-n', '-F', before, '--', 'README.md', 'docs', 'tools', 'shared/src'], { encoding: 'utf8' })
  // lockfiles name other packages' versions; in Kotlin sources only generated headers name the oracle
  const hits = (grep.stdout ?? '').split('\n').filter((l) => l && !/package(-lock)?\.json:/.test(l) &&
    (!l.startsWith('shared/') || l.includes(pkgName)))
  console.log(hits.length ? `still naming ${before} (update those that describe the current oracle; history keeps its version):\n${hits.join('\n')}` : `no file names ${before} any more`)
}
if (failed.length) { console.log(`\nnot regenerated: ${failed.join(', ')}`); process.exit(1) }
