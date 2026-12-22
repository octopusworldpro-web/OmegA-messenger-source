'use strict'

const fs = require('node:fs')
const path = require('node:path')

const root = path.resolve(__dirname, '..')
const modulesDir = path.join(root, 'node_modules')

function findPackageRoot (entry, expectedName) {
  let current = path.dirname(entry)
  while (current.startsWith(modulesDir)) {
    const manifest = path.join(current, 'package.json')
    if (fs.existsSync(manifest)) {
      try {
        if (JSON.parse(fs.readFileSync(manifest, 'utf8')).name === expectedName) return current
      } catch {
        // Ignore unrelated or malformed package manifests while walking dependencies.
      }
    }
    const parent = path.dirname(current)
    if (parent === current) break
    current = parent
  }
  throw new Error(`Cannot locate package root for ${expectedName}: ${entry}`)
}

function findNodeGypPackages (directory, found = []) {
  for (const entry of fs.readdirSync(directory, { withFileTypes: true })) {
    if (!entry.isDirectory() || entry.name === '.bin') continue
    const fullPath = path.join(directory, entry.name)
    const manifest = path.join(fullPath, 'package.json')
    if (fs.existsSync(manifest)) {
      try {
        const pkg = JSON.parse(fs.readFileSync(manifest, 'utf8'))
        if (pkg.name === 'node-gyp') found.push({ directory: fullPath, version: pkg.version })
      } catch {
        // Ignore unrelated or malformed package manifests while walking dependencies.
      }
    }
    // Search nested dependency directories, but do not recurse into package source trees.
    const nested = path.join(fullPath, 'node_modules')
    if (fs.existsSync(nested) && fs.statSync(nested).isDirectory()) findNodeGypPackages(nested, found)
  }
  return found
}

const candidates = findNodeGypPackages(modulesDir).filter(item => item.version === '12.4.0')
if (candidates.length === 0) {
  // On Node 20 npm may use its bundled node-gyp instead of sqlite3's optional peer.
  // The subsequent forced source rebuild remains the authoritative compatibility check.
  process.stdout.write('No project-local node-gyp 12.4.0 found; leaving npm-bundled node-gyp unchanged\n')
  process.exit(0)
}

let patched = 0
let alreadyCompatible = 0

for (const candidate of candidates) {
  const resolvedTar = require.resolve('tar', { paths: [candidate.directory] })
  const tarRoot = findPackageRoot(resolvedTar, 'tar')
  const tarPackage = JSON.parse(fs.readFileSync(path.join(tarRoot, 'package.json'), 'utf8'))

  // tar 7 retains the stream destination API; only tar 8 needs the upstream backport.
  if (tarPackage.version.startsWith('7.')) {
    alreadyCompatible++
    continue
  }
  if (tarPackage.version !== '8.0.5') {
    throw new Error(`Unexpected node-gyp/tar pair: node-gyp@12.4.0 with tar@${tarPackage.version}`)
  }

  const installPath = path.join(candidate.directory, 'lib', 'install.js')
  let source = fs.readFileSync(installPath, 'utf8')
  const oldImport = "const { Transform, promises: { pipeline } } = require('stream')"
  const newImport = "const { Transform, promises: { finished, pipeline } } = require('stream')"
  const oldExtract = `            await pipeline(
              res.body,
              // content checksum
              new ShaSum((_, checksum) => {
                const filename = path.basename(release.tarballUrl).trim()
                contentShasums[filename] = checksum
                log.verbose('content checksum', filename, checksum)
              }),
              tar.extract({
                strip: 1,
                cwd: tarExtractDir,
                filter: isValid,
                onwarn
              })
            )`
  const newExtract = `            await pipeline(
              res.body,
              // content checksum
              new ShaSum((_, checksum) => {
                const filename = path.basename(release.tarballUrl).trim()
                contentShasums[filename] = checksum
                log.verbose('content checksum', filename, checksum)
              }),
              async (source) => {
                await tar.extract({
                  // tar stops reading at the end of the archive, which must not close the download
                  input: source.iterator({ destroyOnReturn: false }),
                  strip: 1,
                  cwd: tarExtractDir,
                  filter: isValid,
                  onwarn
                })
                // read what is left, the checksum covers the whole download
                await finished(source.resume())
              }
            )`

  if (source.includes(newImport) && source.includes('input: source.iterator({ destroyOnReturn: false })')) {
    alreadyCompatible++
    continue
  }
  if (source.split(oldImport).length !== 2 || source.split(oldExtract).length !== 2) {
    throw new Error(`node-gyp 12.4.0 source did not match the reviewed upstream patch context: ${candidate.directory}`)
  }

  source = source.replace(oldImport, newImport).replace(oldExtract, newExtract)
  if (!source.includes(newImport) || !source.includes('input: source.iterator({ destroyOnReturn: false })') || !source.includes('await finished(source.resume())')) {
    throw new Error('Patched node-gyp source failed post-write validation')
  }
  fs.writeFileSync(installPath, source)
  patched++
}

if (patched === 0 && alreadyCompatible === 0) {
  throw new Error('No node-gyp 12.4.0 instance was patched or verified compatible')
}
process.stdout.write(`node-gyp 12.4.0 compatibility verified: ${patched} tar 8 backport(s), ${alreadyCompatible} already-compatible instance(s)\n`)
