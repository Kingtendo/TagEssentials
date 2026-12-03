'use strict';

// Builds the runtime name table for Ornithe (Fabric) 1.8.9 clients such as
// One Client. Ornithe runs Minecraft under Calamus gen2 intermediary names, so
// each row maps the obfuscated name the mod is written against to the
// intermediary name the running game uses.

const fs = require('fs');
const path = require('path');

const repo = path.resolve(__dirname, '..');
const tinyPath = path.join(
  repo, 'third_party', 'ornithe', 'calamus-intermediary-gen2', '1.8.9', 'mappings.tiny');
const outputPath = path.join(repo, 'TagEssentialsMod', 'OrnitheMappings.generated.h');

function quote(value) {
  return JSON.stringify(value).replace(/\\u([0-9a-fA-F]{4})/g, (_, hex) => {
    return `\\x${hex.slice(0, 2)}\\x${hex.slice(2)}`;
  });
}

const lines = fs.readFileSync(tinyPath, 'utf8').split(/\r?\n/);
const header = lines[0].split('\t');
if (header[0] !== 'v1' || header[1] !== 'official' || header[2] !== 'intermediary') {
  throw new Error(`Unexpected tiny header: ${lines[0]}`);
}

const classNames = new Map();
for (const line of lines) {
  const parts = line.split('\t');
  if (parts[0] === 'CLASS' && parts.length >= 3) classNames.set(parts[1], parts[2]);
}

const classes = [];
const fields = [];
const methods = [];
for (const [obfuscated, named] of classNames) classes.push({ obfuscated, named });

for (const line of lines) {
  const parts = line.split('\t');
  if ((parts[0] !== 'FIELD' && parts[0] !== 'METHOD') || parts.length < 5) continue;
  const [kind, ownerObfuscated, descriptor, obfuscated, named] = parts;
  const owner = classNames.get(ownerObfuscated) || ownerObfuscated;
  if (kind === 'FIELD') fields.push({ owner, obfuscated, named });
  else methods.push({ owner, obfuscated, descriptor, named });
}

classes.sort((a, b) => a.obfuscated.localeCompare(b.obfuscated));
fields.sort((a, b) =>
  a.owner.localeCompare(b.owner) || a.obfuscated.localeCompare(b.obfuscated));
methods.sort((a, b) =>
  a.owner.localeCompare(b.owner) ||
  a.obfuscated.localeCompare(b.obfuscated) ||
  a.descriptor.localeCompare(b.descriptor));

const output = [];
output.push('#pragma once');
output.push('');
output.push('// Generated from OrnitheMC Calamus gen2 intermediary for Minecraft 1.8.9');
output.push('// (CC0 1.0; see third_party/ornithe/LICENSE.txt).');
output.push('// Regenerate with: node tools\\generate_ornithe_mappings.js');
output.push('#include "NameMappingTypes.h"');
output.push('');
output.push('static const ClassNameMapping kOrnitheClassNameMappings[] = {');
for (const entry of classes) {
  output.push(`    { ${quote(entry.obfuscated)}, ${quote(entry.named)} },`);
}
output.push('};');
output.push('');
output.push('static const FieldNameMapping kOrnitheFieldNameMappings[] = {');
for (const entry of fields) {
  output.push(`    { ${quote(entry.owner)}, ${quote(entry.obfuscated)}, ${quote(entry.named)}, nullptr },`);
}
output.push('};');
output.push('');
output.push('static const MethodNameMapping kOrnitheMethodNameMappings[] = {');
for (const entry of methods) {
  output.push(`    { ${quote(entry.owner)}, ${quote(entry.obfuscated)}, ${quote(entry.descriptor)}, ${quote(entry.named)}, nullptr },`);
}
output.push('};');

fs.writeFileSync(outputPath, `${output.join('\n')}\n`, 'utf8');
process.stdout.write(
  `Generated ${path.relative(repo, outputPath)}: ` +
  `${classes.length} classes, ${fields.length} fields, ${methods.length} methods\n`);
