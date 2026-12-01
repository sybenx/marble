// Search's rules, shared with Marble Android: android/app/src/test/resources/search/vectors.json (SearchVectorsTest.kt
// reads the same file). Marble Web must give the answers written there.
//   node tools/search-vectors.test.mjs
import { readFileSync } from "node:fs";
import { hasWords, mentions, wordsOf, terms } from "../site/js/words.js";
import { rankProfiles, isBridged, matchesQuery } from "../site/js/search-rank.js";
import { anyone } from "../site/js/author-query.js";
import { relevant } from "../site/js/private-relays.js";

const v = JSON.parse(readFileSync(new URL("../android/app/src/test/resources/search/vectors.json", import.meta.url), "utf8"));
let n = 0;
const ok = (c, m) => { if (!c) throw new Error("FAIL: " + m); n++; };
const pk = (s) => s.padEnd(64, "0");

for (const c of v.words.cases) {
  const tags = [...(c.tags || []), ...(c.title ? [["title", c.title]] : []), ...(c.summary ? [["summary", c.summary]] : [])];
  const e = { id: "x", kind: 1, pubkey: "a".repeat(64), created_at: 1, tags, content: c.text };
  const what = `"${c.q}" in "${c.text}"`;
  ok(mentions(e, c.q) === c.all, `every word: ${what}`);
  ok(hasWords(wordsOf(e), c.q) === c.all, `every word (hasWords): ${what}`);
  if (c.any !== undefined) ok(mentions(e, c.q, false) === c.any, `any word: ${what}`);
  // your archive keeps the same posts (no words: none, it asks the archive for nothing)
  ok((relevant([e], c.q).length === 1) === (terms(c.q).length > 0 && c.all), `archive: ${what}`);
}

// People as search.js ranks them: bridged copies out unless followed, then rankProfiles with what's known.
const profilesOf = (c) => c.people.map((p) => ({ pubkey: pk(p.pk), name: p.name, display_name: p.name, nip05: p.nip05 || "", about: p.about || "" }));
const signalsOf = (c) => ({
  follows: new Set(c.people.filter((p) => p.follow).map((p) => pk(p.pk))),
  verified: new Map(c.people.filter((p) => p.verified).map((p) => [pk(p.pk), true])),
  followers: new Map(c.people.filter((p) => p.followers !== undefined).map((p) => [pk(p.pk), p.followers])),
});
for (const c of v.people.cases) {
  const s = signalsOf(c);
  const shown = profilesOf(c).filter((p) => (!isBridged(p) || s.follows.has(p.pubkey)) && matchesQuery(p, c.q));
  const order = rankProfiles(shown, c.q, s).map((p) => p.pubkey);
  for (const d of c.dropped || []) ok(!order.includes(pk(d)), `"${c.q}": ${d} isn't shown`);
  for (const [a, b] of c.before || []) {
    const i = order.indexOf(pk(a)), j = order.indexOf(pk(b));
    ok(i >= 0 && j >= 0 && i < j, `"${c.q}": ${a} before ${b} (${order.map((x) => x.slice(0, 2))})`);
  }
}

// from:name, nobody you follow: anyone() over people search's order.
for (const c of v.from.cases) {
  const ranked = rankProfiles(profilesOf(c), c.name, signalsOf(c));
  const got = anyone(ranked, c.name)?.author ?? null;
  ok(got === (c.author ? pk(c.author) : null), `from:${c.name}: ${got?.slice(0, 2)} vs ${c.author}`);
}

console.log(`search vectors: ${n} checks passed`);
