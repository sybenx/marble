// Whether a post has the words you typed: one rule for every list search shows (posts, someone's posts, your archive,
// stories, your things), the same as Marble Android's Words (Search.kt). The rule and its cases are in
// android/app/src/test/resources/search/vectors.json, which both platforms' tests must pass
// (node tools/search-vectors.test.mjs here). A search server may take a post with any one of the words, or ignore the
// search and send everything: only the posts this says yes to are shown.

const OPERATOR = /^[a-zA-Z_]+:\S+$/;
const LINK = /(?:https?:\/\/|nostr:|blossom:)\S+/gi;
const NOT_WORD = /[^\p{L}\p{N}]+/gu;
// Scripts written without spaces between words: matched anywhere.
const UNSPACED = /[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Thai}]/u;
const escape = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");

/** Lower case, compatibility form, everything but letters and digits a single space. */
export const norm = (s) => String(s || "").normalize("NFKC").toLowerCase().replace(NOT_WORD, " ").trim();

const tag = (e, k) => (e.tags || []).find((t) => t[0] === k)?.[1] || "";
/** What of post e is searched: its text (links and nostr: references out), title, summary and #tags. */
export const wordsOf = (e) => [String(e.content || "").replace(LINK, " "), tag(e, "title"), tag(e, "summary"),
  (e.tags || []).filter((t) => t[0] === "t" && t[1]).map((t) => t[1]).join(" ")].join(" ");

/** The words of q to look for, operators (sort:top, language:en…) aside; each a phrase of parts ("self-hosting"). */
export const terms = (q) => String(q || "").trim().split(/\s+/).filter((w) => w && !OPERATOR.test(w))
  .map((w) => norm(w).split(" ").filter(Boolean)).filter((p) => p.length);

function pattern(parts) {
  const last = parts.at(-1), w = last.length > 4 ? last.replace(/(ing|ed|s)$/, "") : last;
  const end = w.length > 3 && w.endsWith("e") ? escape(w.slice(0, -1)) + "(?:e|es|ed|er|ers|ing)" : escape(w) + "(?:e|es|s|ed|ing|er|ers)?";
  return new RegExp("(?:^| )" + [...parts.slice(0, -1).map(escape), end].join(" ?") + "(?= |$)", "u");
}

/** Whether text has the words of q: all of them, or (all false) at least one. No words: yes. */
export function hasWords(text, q, all = true) {
  const ts = terms(q);
  if (!ts.length) return true;
  const t = norm(text);
  const found = (p) => (p.some((x) => UNSPACED.test(x)) ? t.includes(p.join(" ")) : pattern(p).test(t));
  return all ? ts.every(found) : ts.some(found);
}

/** Whether post e has every word of q (or one, with all false). */
export const mentions = (e, q, all = true) => hasWords(wordsOf(e), q, all);
