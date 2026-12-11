// Drift guard for the toolchain pins that no Dependabot ecosystem moves together (node built-ins only;
// see .claude/docs/dependencies.md "CI toolchain pins and scans"):
//   node: mise.toml == .nvmrc == every `FROM node:<v>-…` in the Dockerfile
//   java: mise.toml (temurin-<v>+<build>) == every `java-version:` in ci.yml == every `eclipse-temurin:<v>_<build>` in the Dockerfile
// Run from anywhere: node scripts/check-toolchain-pins.mjs — exits 1 with one line per mismatch.
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (f) => readFileSync(join(root, f), "utf8");
const all = (text, re) => [...text.matchAll(re)].map((m) => m[1]);

const mise = read("mise.toml");
const dockerfile = read("Dockerfile");
const ci = read(".github/workflows/ci.yml");

const misePin = (tool) => mise.match(new RegExp(`^${tool}\\s*=\\s*"([^"]+)"`, "m"))?.[1];
const problems = [];
const expect = (label, want, wantFrom, got) => {
  if (got.length === 0) problems.push(`${label}: no pin found (expected ${want} from ${wantFrom})`);
  for (const g of got) if (g !== want) problems.push(`${label}: found ${g}, expected ${want} (${wantFrom})`);
};

const node = misePin("node");
const javaRaw = misePin("java");
const javaMatch = javaRaw?.match(/^temurin-(\d+\.\d+\.\d+)(?:\.(\d+))?\+(\d+)(?:\.0\.LTS)?$/);
if (!node) problems.push("mise.toml: no node pin");
if (!javaMatch) problems.push(`mise.toml: cannot read the Temurin release and build from "${javaRaw}"`);

if (node) {
  expect(".nvmrc", node, "mise.toml node", [read(".nvmrc").trim().replace(/^v/, "")]);
  expect("Dockerfile node tag", node, "mise.toml node", all(dockerfile, /^FROM node:([\d.]+)-/gm));
}
if (javaMatch) {
  const [, release, respin, build] = javaMatch;
  // setup-java 6.3+ places the respin in the requested SemVer build metadata.
  const ciVersion = `${release}+${respin ? `${respin}.` : ""}${build}`;
  const dockerVersion = `${release}${respin ? `.${respin}` : ""}_${build}`;
  const dockerPins = all(dockerfile, /^FROM eclipse-temurin:([^@\s]+)/gm).map((tag) => tag.split("-")[0]);
  expect("ci.yml java-version", ciVersion, "mise.toml java", all(ci, /^\s*java-version:\s*(\S+)/gm));
  expect("Dockerfile eclipse-temurin tag", dockerVersion, "mise.toml java", dockerPins);
}

if (problems.length) {
  console.error("Toolchain pins have drifted apart — bump mise.toml, .nvmrc, ci.yml and the Dockerfile together:");
  for (const p of problems) console.error(`  - ${p}`);
  process.exit(1);
}
console.log(`toolchain pins agree: node ${node}, ${javaRaw}`);
