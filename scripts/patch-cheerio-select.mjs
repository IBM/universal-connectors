#!/usr/bin/env node

/**
 * GRD-144073: make the published cheerio-select@2.1.0 work with the
 * domutils 4 dependency chain forced by "overrides" in package.json.
 *
 * Why this exists
 * - domutils < 4.1.0 is affected by CVE-2026-145158, -145164, -145165,
 *   -145166 and -145167. The only fixed line is domutils >= 4.1.0.
 * - cheerio -> cheerio-select@2.1.0 (the latest npm release, 2022-05) still
 *   targets css-select 5 and domutils 3. The fix is on the cheerio-select
 *   "master" branch but has not been published to npm.
 * - With domutils 4 / css-select 7 forced via "overrides", cheerio-select 2.1.0
 *   needs exactly these changes, which mirror what cheerio-select master does:
 *     1. css-select's internal `_compileToken` was renamed `_compileUnsafe`.
 *     2. domutils 4 no longer exports `isTag`; it comes from domhandler.
 *     3. The adapter passed to css-select's `prepareContext` must provide `isTag`.
 *     4. css-select 7 no longer exports `filters`, `pseudos` and `aliases`
 *        (cheerio-select master removed them too). The ESM entry re-exports them
 *        statically, which would throw a SyntaxError on import, so that line is
 *        dropped. cheerio does not use these exports.
 *
 * What it does
 * - Edits node_modules/cheerio-select/lib/index.js (CommonJS) and
 *   node_modules/cheerio-select/lib/esm/index.js (ESM) in place.
 * - Runs from the "postinstall" script, so `npm ci` / `npm install` apply it.
 * - Idempotent: files that already carry the marker are skipped.
 * - Fails loudly (exit code 1, nothing written) if cheerio-select is not
 *   exactly 2.1.0 or any expected code pattern is missing, so an upstream change
 *   can never be patched blindly.
 *
 * `npm ci --ignore-scripts` is NOT supported
 * - It skips this script. The unpatched cheerio-select then fails against
 *   css-select 7, so the site build fails with
 *   "TypeError: ... _compileToken is not a function".
 *   The build never passes with a half-applied or missing patch.
 *
 * Maintenance: when to remove this script
 * - When upgrading cheerio, cheerio-select or Docusaurus (or search-local),
 *   re-evaluate whether this script and the related "overrides" in package.json
 *   (domutils, domhandler, dom-serializer, domelementtype, css-select,
 *   css-what, htmlparser2) can be deleted. Once a released cheerio-select
 *   supports domutils 4 natively, remove the "postinstall" script, this file
 *   and those overrides, then re-run `npm install` and `npm run build`.
 *   If cheerio-select is no longer installed, this script fails on purpose;
 *   that is the signal to remove it.
 */

import fs from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath} from 'node:url';

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const packageDir = path.join(repoRoot, 'node_modules', 'cheerio-select');
const expectedVersion = '2.1.0';
const marker = 'GRD-144073 patched';

/** Replace every occurrence of `from`; require at least one match. */
function replaceAll(source, from, to, label) {
  if (!source.includes(from)) {
    throw new Error(`pattern not found: ${label}`);
  }
  return source.split(from).join(to);
}

function patchCommonJs(source) {
  let out = source;
  out = replaceAll(out, 'css_select_1._compileToken', 'css_select_1._compileUnsafe', '_compileToken');
  out = replaceAll(out, 'DomUtils.isTag', 'domhandler_1.isTag', 'DomUtils.isTag');
  out = replaceAll(
    out,
    'prepareContext)(result, DomUtils, true)',
    'prepareContext)(result, DomAdapter, true)',
    'prepareContext(result, ...)',
  );
  out = replaceAll(
    out,
    'prepareContext)(root, DomUtils,',
    'prepareContext)(root, DomAdapter,',
    'prepareContext(root, ...)',
  );
  out = replaceAll(
    out,
    'var DomUtils = __importStar(require("domutils"));',
    `var DomUtils = __importStar(require("domutils"));\n` +
      `// ${marker}\n` +
      `var domhandler_1 = require("domhandler");\n` +
      `var DomAdapter = Object.assign({}, DomUtils, { isTag: domhandler_1.isTag });`,
    'domutils require',
  );
  return out;
}

function patchEsm(source) {
  let out = source;
  out = replaceAll(out, '_compileToken as compileToken', '_compileUnsafe as compileToken', '_compileToken import');
  out = replaceAll(out, 'DomUtils.isTag', 'isTag', 'DomUtils.isTag');
  out = replaceAll(out, 'prepareContext(result, DomUtils, true)', 'prepareContext(result, DomAdapter, true)', 'prepareContext(result, ...)');
  out = replaceAll(out, 'prepareContext(root, DomUtils,', 'prepareContext(root, DomAdapter,', 'prepareContext(root, ...)');
  out = replaceAll(
    out,
    'export { filters, pseudos, aliases } from "css-select";',
    '// filters, pseudos and aliases are no longer provided by css-select 7.',
    'css-select re-export',
  );
  out = replaceAll(
    out,
    'import * as DomUtils from "domutils";',
    `import * as DomUtils from "domutils";\n` +
      `// ${marker}\n` +
      `import { isTag } from "domhandler";\n` +
      `const DomAdapter = { ...DomUtils, isTag };`,
    'domutils import',
  );
  return out;
}

const targets = [
  {file: path.join(packageDir, 'lib', 'index.js'), patch: patchCommonJs},
  {file: path.join(packageDir, 'lib', 'esm', 'index.js'), patch: patchEsm},
];

async function main() {
  let manifest;
  try {
    manifest = JSON.parse(await fs.readFile(path.join(packageDir, 'package.json'), 'utf8'));
  } catch (error) {
    if (error.code !== 'ENOENT') {
      throw error;
    }
    throw new Error(
      'node_modules/cheerio-select is not installed. If cheerio-select is no longer a dependency, ' +
        'remove scripts/patch-cheerio-select.mjs, the "postinstall" script and the related "overrides".',
    );
  }
  if (manifest.version !== expectedVersion) {
    throw new Error(
      `cheerio-select ${manifest.version} is installed, but this patch only targets ${expectedVersion}. ` +
        'Re-evaluate whether the patch and the related "overrides" in package.json are still needed.',
    );
  }

  const pending = [];
  for (const {file, patch} of targets) {
    const original = await fs.readFile(file, 'utf8');
    if (original.includes(marker)) {
      continue;
    }
    pending.push({file, content: patch(original)});
  }

  // Write only after every file was patched in memory, so a failure leaves nothing half-patched.
  for (const {file, content} of pending) {
    await fs.writeFile(file, content, 'utf8');
  }

  const patched = pending.length;
  console.log(
    patched === 0
      ? 'cheerio-select already patched; nothing to do.'
      : `Patched cheerio-select ${expectedVersion} (${patched} file${patched === 1 ? '' : 's'}).`,
  );
}

main().catch((error) => {
  console.error(`patch-cheerio-select: ${error.message}`);
  process.exit(1);
});
