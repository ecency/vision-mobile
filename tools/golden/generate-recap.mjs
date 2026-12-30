// Golden cases for the year recap client (RecapGoldenVectors.kt): for each synthetic API answer, the request the
// SDK's recap module sends and what it makes of the answer (the parsed recap, an "unavailable" result, or a
// RecapApiError with its status). Synthetic accounts and texts only. No network: fetch is stubbed.
//
//   npm install --prefix /tmp/golden-recap @ecency/sdk@2.12.10 @tanstack/react-query@5 react
//   GOLDEN_MODULES=/tmp/golden-recap node tools/golden/generate-recap.mjs \
//     shared/src/commonTest/kotlin/com/ecency/core/api/ecency/RecapGoldenVectors.kt
import { createRequire } from 'node:module'
import { readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

const base = process.env.GOLDEN_MODULES
if (!base) throw new Error('set GOLDEN_MODULES to the scratch install (see the header)')
const require = createRequire(join(base, 'package.json'))
const sdk = await import(require.resolve('@ecency/sdk'))
const out = process.argv[2]
if (!out) throw new Error('usage: generate-recap.mjs <output.kt>')
const sdkVersion = JSON.parse(readFileSync(join(base, 'node_modules', '@ecency/sdk', 'package.json'), 'utf8')).version
if (sdkVersion !== '2.12.10') throw new Error(`expected @ecency/sdk 2.12.10, found ${sdkVersion}`)

const { CONFIG, ConfigManager } = sdk
CONFIG.privateApiHost = 'https://ecency.com'
ConfigManager.setDmcaLists({ posts: ['@recap-writer/listed-post', '@recap-other/listed-in-community'] })

let sent = null
let reply = null
globalThis.fetch = async (url, init) => {
  sent = { method: init?.method ?? 'GET', url: String(url), body: init?.body ? JSON.parse(init.body) : null }
  const { status, body } = reply
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => (body === undefined ? Promise.reject(new SyntaxError('no json')) : JSON.parse(body)),
  }
}

const ACCOUNT = 'recap-writer'
const META = { year: 2026, computed_at: '2026-12-17T04:24:01+01:00', final: false }
const account = (extra = {}) => ({
  year: 2026, light: false, posts: 325, waves: 1749, words: 243086,
  months: [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12], account: ACCOUNT, persona: 'builder', comments: 12445,
  first_day: '2026-01-01',
  supported: [{ votes: 169, account: 'recap-friend', replies: 199 }],
  top_posts: [
    { image: 'https://images.example/a.jpg', title: 'A walk to the [old] market', votes: 1100, created: '2026-08-30T04:12:36', comments: 21, permlink: 'a-walk-to-the-market', community: 'hive-100001' },
    { image: null, title: 'Listed', votes: 900, created: '2026-03-01T10:00:00', comments: 3, permlink: 'listed-post', community: null },
    { title: 'No image or community', votes: 10, comments: 0, permlink: 'plain-post' },
  ],
  supporters: [{ votes: 312, account: 'recap-fan', replies: 316 }, { account: 5 }],
  votes_cast: 12456, active_days: 348,
  communities: [
    { posts: 146, authors: 999, comments: 1695, community: 'hive-100001', author_rank: 4, commenter_top_percent: 1 },
    { posts: 2, comments: 0, community: 'hive-100002' },
    { posts: 'x', comments: 1, community: 'hive-100003' },
  ],
  quests_done: 552, top_percent: { posts: 4, waves: 3, words: 2, comments: 1, votes: 7 }, ecency_posts: 325,
  member_since: '2017-05-06', busiest_month: 4, new_followers: 425, longest_streak: 324, busiest_weekday: 3,
  previous_year_posts: 316,
  ...extra,
})
const community = (extra = {}) => ({
  community: 'hive-100001', year: 2026, posts: 1200, comments: 5400, active_authors: 310, first_time_authors: 41,
  commenters: 800, busiest_month: 11, months: [100, 90, 80, 70, 60, 50, 40, 30, 20, 10, 5, 0],
  top_posts: [
    { author: 'recap-writer', permlink: 'a-walk-to-the-market', title: 'A walk', image: 'https://images.example/a.jpg', votes: 1100, comments: 21 },
    { author: 'recap-other', permlink: 'listed-in-community', title: 'Listed', image: null, votes: 5, comments: 1 },
    { author: 'recap-other', permlink: 'bad', title: 7, votes: 5, comments: 1 },
  ],
  top_authors: [{ account: 'recap-writer', posts: 146 }, { account: '', posts: 1 }],
  most_replies: [{ account: 'recap-fan', comments: 400 }],
  ...extra,
})
const owner = (recapExtra = {}, extra = {}) => ({
  meta: META, hidden: false,
  recap: { ...account(recapExtra), rewards: { author_hp: 1234.567, author_hbd: 89.1, author_hive: 0, curation_hp: 456.25 }, points_activity: 9876.5, points_delegation: 1000 },
  ...extra,
})
const j = (v) => JSON.stringify(v)

const cases = [
  // public account recap
  ['account_ok', 'account', [2026, ACCOUNT], 200, j({ meta: META, recap: account() })],
  ['account_at_name_upper', 'account', [2026, '@Recap-Writer'], 200, j({ meta: META, recap: account() })],
  ['account_public_money_dropped', 'account', [2026, ACCOUNT], 200, j({ meta: META, recap: account({ rewards: { author_hp: 1 }, points: 99, points_activity: 9, points_delegation: 90 }) })],
  ['account_light', 'account', [2026, ACCOUNT], 200, j({ meta: { ...META, final: true }, recap: account({ light: true, persona: 'regular', busiest_month: null, busiest_weekday: null, member_since: null, previous_year_posts: null }) })],
  ['account_month_out_of_range', 'account', [2026, ACCOUNT], 200, j({ meta: META, recap: account({ busiest_month: 13, busiest_weekday: 7 }) })],
  ['account_other_account', 'account', [2026, ACCOUNT], 200, j({ meta: META, recap: account({ account: 'someone-else' }) })],
  ['account_other_year', 'account', [2026, ACCOUNT], 200, j({ meta: META, recap: account({ year: 2025 }) })],
  ['account_meta_other_year', 'account', [2026, ACCOUNT], 200, j({ meta: { ...META, year: 2025 }, recap: account() })],
  ['account_unknown_persona', 'account', [2026, ACCOUNT], 200, j({ meta: META, recap: account({ persona: 'wizard' }) })],
  ['account_bad_count', 'account', [2026, ACCOUNT], 200, j({ meta: META, recap: account({ posts: 'many' }) })],
  ['account_negative_count', 'account', [2026, ACCOUNT], 200, j({ meta: META, recap: account({ words: -1 }) })],
  ['account_short_months', 'account', [2026, ACCOUNT], 200, j({ meta: META, recap: account({ months: [1, 2] }) })],
  ['account_light_not_bool', 'account', [2026, ACCOUNT], 200, j({ meta: META, recap: account({ light: 'no' }) })],
  ['account_hidden', 'account', [2026, ACCOUNT], 404, j({ reason: 'hidden' })],
  ['account_not_eligible', 'account', [2026, ACCOUNT], 404, j({ reason: 'not_eligible' })],
  ['account_not_found', 'account', [2015, ACCOUNT], 404, j({ reason: 'not_found' })],
  ['account_404_unknown_reason', 'account', [2026, ACCOUNT], 404, j({ reason: 'gone' })],
  ['account_404_no_body', 'account', [2026, ACCOUNT], 404, undefined],
  ['account_500', 'account', [2026, ACCOUNT], 500, j({ error: 'boom' })],
  ['account_200_not_json', 'account', [2026, ACCOUNT], 200, undefined],
  // community recap
  ['community_ok', 'community', [2026, 'hive-100001'], 200, j({ meta: META, recap: community() })],
  ['community_too_few', 'community', [2026, 'hive-100001'], 404, j({ reason: 'too_few_posts', posts: 3 })],
  ['community_not_found', 'community', [2026, 'hive-100001'], 404, j({ reason: 'not_found' })],
  ['community_other_name', 'community', [2026, 'hive-100001'], 200, j({ meta: META, recap: community({ community: 'hive-999999' }) })],
  ['community_bad_months', 'community', [2026, 'hive-100001'], 200, j({ meta: META, recap: community({ months: 'x' }) })],
  // owner recap
  ['owner_ok', 'owner', ['the-code', 2026, ACCOUNT], 200, j(owner())],
  ['owner_hidden', 'owner', ['the-code', 2026, ACCOUNT], 200, j(owner({}, { hidden: true }))],
  ['owner_no_points_split', 'owner', ['the-code', 2026, ACCOUNT], 200, j({ meta: META, hidden: false, recap: { ...account(), rewards: { author_hp: 1, author_hbd: 2, author_hive: 3, curation_hp: 4 } } })],
  ['owner_bad_points', 'owner', ['the-code', 2026, ACCOUNT], 200, j({ meta: META, hidden: false, recap: { ...account(), rewards: { author_hp: 1, author_hbd: 2, author_hive: 3, curation_hp: 4 }, points_activity: 'lots' } })],
  ['owner_no_rewards', 'owner', ['the-code', 2026, ACCOUNT], 200, j({ meta: META, hidden: false, recap: account() })],
  ['owner_other_account', 'owner', ['the-code', 2026, ACCOUNT], 200, j(owner({ account: 'someone-else' }))],
  ['owner_hidden_missing', 'owner', ['the-code', 2026, ACCOUNT], 200, j({ meta: META, recap: owner().recap })],
  ['owner_401', 'owner', ['the-code', 2026, ACCOUNT], 401, j({ error: 'no' })],
  // the hide switch
  ['visibility_hide', 'visibility', ['the-code', 2026, true], 200, j({ hidden: true })],
  ['visibility_show', 'visibility', ['the-code', 2026, false], 200, j({ hidden: false })],
  ['visibility_bad_answer', 'visibility', ['the-code', 2026, true], 200, j({ ok: true })],
  ['visibility_500', 'visibility', ['the-code', 2026, false], 500, j({ error: 'boom' })],
]

const call = {
  account: (y, a) => sdk.getRecapRequest(y, a),
  community: (y, c) => sdk.getCommunityRecapRequest(y, c),
  owner: (code, y, a) => sdk.getOwnerRecapRequest(code, y, a),
  visibility: (code, y, h) => sdk.setRecapVisibilityRequest(code, y, h),
}

const kt = (s) => JSON.stringify(s).replace(/\$/g, '\\$')
const rows = []
for (const [name, kind, args, status, body] of cases) {
  sent = null
  reply = { status, body }
  let result
  try {
    result = { ok: await call[kind](...args) }
  } catch (e) {
    if (!(e instanceof sdk.RecapApiError)) throw e
    result = { error: e.status }
  }
  // the code travels in the body: the native client adds it itself, so it is left out of the comparison
  const request = { ...sent, body: sent.body && Object.fromEntries(Object.entries(sent.body).filter(([k]) => k !== 'code')) }
  rows.push(`        RecapVector(${kt(name)}, ${kt(kind)}, ${kt(JSON.stringify(args))}, ${status}, ${body === undefined ? 'null' : kt(body)},\n` +
    `            ${kt(JSON.stringify(request))},\n            ${kt(JSON.stringify(result))}),`)
}

writeFileSync(out, `// Generated by tools/golden/generate-recap.mjs from @ecency/sdk ${sdkVersion}. Do not edit.
package com.ecency.core.api.ecency

/** One recap API answer: what the SDK sent for [args] and what it made of [status] and [body]. */
data class RecapVector(
    val name: String,
    val kind: String,
    val args: String,
    val status: Int,
    val body: String?,
    val request: String,
    val result: String,
)

/** DMCA-listed posts the SDK was configured with for these cases. */
val RECAP_DMCA_POSTS = listOf("@recap-writer/listed-post", "@recap-other/listed-in-community")

val RECAP_VECTORS = listOf(
${rows.join('\n')}
)
`)
console.log(`wrote ${rows.length} recap cases`)
