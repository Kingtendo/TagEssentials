'use strict';

// Builds the runtime name tables for CheatBreaker 1.8.9. CheatBreaker renames
// every game class and member itself, so the names come from matching a local
// client build against vanilla (tools/cheatbreaker-matcher). Each build gets its
// own table, limited to the names TagEssentials actually looks up.
//
//   node tools/generate_cheatbreaker_mappings.js <build-id> <matches.tsv>   add or replace a build
//   node tools/generate_cheatbreaker_mappings.js                            regenerate the header only

const fs = require('fs');
const path = require('path');

const repo = path.resolve(__dirname, '..');
const sourcePath = path.join(repo, 'TagEssentialsMod', 'TagEssentialsMod.cpp');
const buildsDirectory = path.join(__dirname, 'cheatbreaker-matcher', 'builds');
const outputPath = path.join(repo, 'TagEssentialsMod', 'CheatBreakerMappings.generated.h');

const OBFUSCATED_CLASS = /^[a-z]{1,3}(\$[0-9a-z]+)?$/;
const DESCRIPTOR = /^(\((\[*([ZBCSIJFD]|L[^;()]+;))*\))?\[*([ZBCSIJFDV]|L[^;()]+;)$/;
// Below these the match is a guess; see the README for how to check one by hand.
const MIN_CLASS_SCORE = 0.4;

function readRows(file) {
  return fs.readFileSync(file, 'utf8').split(/\r?\n/)
    .filter((line) => line && !line.startsWith('#')).map((line) => line.split('\t'));
}

// The vanilla classes and (name, descriptor) pairs named in the mod's source.
function readLookups() {
  const source = fs.readFileSync(sourcePath, 'utf8');
  const classes = new Set();
  const members = new Set();
  const classCall =
    /(?:FindClassLoose|ReflectGameField|ReflectGameMethod|GetRuntimeClassNameFor|FindLunarNamedClass)\(\s*(?:\w+\s*,\s*)?"([^"]+)"/g;
  for (const match of source.matchAll(classCall)) {
    if (OBFUSCATED_CLASS.test(match[1])) classes.add(match[1]);
  }
  for (const match of source.matchAll(/"([\w$]+)"(?=\s*,\s*"([^"]*)")/g)) {
    if (DESCRIPTOR.test(match[2])) members.add(`${match[1]} ${match[2]}`);
  }
  for (const literal of source.matchAll(/"([^"\n]*)"/g)) {
    if (!DESCRIPTOR.test(literal[1])) continue;
    for (const type of literal[1].matchAll(/L([^;]+);/g)) {
      if (OBFUSCATED_CLASS.test(type[1])) classes.add(type[1]);
    }
  }
  return { classes, members };
}

function selectRows(rows) {
  const lookups = readLookups();
  const classRows = new Map(rows.filter((row) => row[0] === 'CLASS').map((row) => [row[1], row]));
  const wanted = new Set();
  const missing = [];
  for (const name of lookups.classes) {
    if (!classRows.has(name)) {
      missing.push(name);
      continue;
    }
    // Inherited members are listed under the class that declares them.
    for (let current = name; classRows.has(current) && !wanted.has(current);) {
      wanted.add(current);
      current = classRows.get(current)[6];
    }
  }
  if (missing.length) throw new Error(`No match for classes the mod needs: ${missing.join(', ')}`);

  const selected = [];
  for (const row of rows) {
    if (!wanted.has(row[1])) continue;
    if (row[0] === 'CLASS') {
      if (Number(row[3]) < MIN_CLASS_SCORE) console.warn(`Weak class match ${row[1]} -> ${row[2]} (${row[3]})`);
      selected.push(['CLASS', row[1], row[2]]);
    }
    else if (row[0] === 'FIELD' && lookups.members.has(`${row[2]} ${row[3]}`)) {
      selected.push(['FIELD', row[1], row[2], row[4]]);
    }
    else if (row[0] === 'METHOD' && lookups.members.has(`${row[2]} ${row[3]}`)) {
      selected.push(['METHOD', row[1], row[2], row[3], row[4]]);
    }
    else if (row[0] === 'UNMATCHED' && lookups.members.has(`${row[2]} ${row[3]}`)) {
      console.warn(`No match for ${row[1]}.${row[2]} ${row[3]}; check whether the mod uses it`);
    }
  }
  return selected.map((row) => row.join('\t')).sort();
}

function writeHeader() {
  const builds = fs.readdirSync(buildsDirectory).filter((name) => name.endsWith('.tsv')).sort().reverse();
  const quote = (value) => JSON.stringify(value);
  const output = [
    '#pragma once',
    '',
    '// CheatBreaker 1.8.9 runtime names, one table per client build, limited to the',
    '// names TagEssentials looks up. Matched with tools/cheatbreaker-matcher.',
    '// Regenerate with: node tools\\generate_cheatbreaker_mappings.js',
    '#include "NameMappingTypes.h"',
  ];
  const table = [];
  builds.forEach((file, index) => {
    const rows = readRows(path.join(buildsDirectory, file));
    const owners = new Map(rows.filter((row) => row[0] === 'CLASS').map((row) => [row[1], row[2]]));
    const sections = [
      ['ClassNameMapping', 'Class', rows.filter((row) => row[0] === 'CLASS')
        .map((row) => [row[1], row[2]].map(quote).join(', '))],
      ['FieldNameMapping', 'Field', rows.filter((row) => row[0] === 'FIELD')
        .map((row) => `${[owners.get(row[1]), row[2], row[3]].map(quote).join(', ')}, nullptr`)],
      ['MethodNameMapping', 'Method', rows.filter((row) => row[0] === 'METHOD')
        .map((row) => `${[owners.get(row[1]), row[2], row[3], row[4]].map(quote).join(', ')}, nullptr`)],
    ];
    const names = [];
    for (const [type, kind, entries] of sections) {
      const name = `kCheatBreaker${index}${kind}Names`;
      output.push('', `static const ${type} ${name}[] = {`, ...entries.map((entry) => `    { ${entry} },`), '};');
      names.push(name, String(entries.length));
    }
    table.push(`    { ${quote(file.replace(/\.tsv$/, ''))}, { ${names.join(', ')} } },`);
  });
  output.push('', 'static const CheatBreakerBuild kCheatBreakerBuilds[] = {', ...table, '};');
  fs.writeFileSync(outputPath, `${output.join('\n')}\n`, 'utf8');
  process.stdout.write(`Generated ${path.relative(repo, outputPath)}: ${builds.length} build(s)\n`);
}

const [buildId, matchesPath] = process.argv.slice(2);
if (buildId) {
  if (!matchesPath || !/^[\w.-]+$/.test(buildId)) {
    console.error('usage: node tools/generate_cheatbreaker_mappings.js [<build-id> <matches.tsv>]');
    process.exit(2);
  }
  const selected = selectRows(readRows(matchesPath));
  fs.mkdirSync(buildsDirectory, { recursive: true });
  fs.writeFileSync(path.join(buildsDirectory, `${buildId}.tsv`), `${selected.join('\n')}\n`, 'utf8');
  process.stdout.write(`Build ${buildId}: ${selected.length} names\n`);
}
writeHeader();
