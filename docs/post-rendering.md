# Native post rendering

Post bodies are rendered natively. No JS engine, no WebView for text (#3575).

```
markdown --Markdown.render--> HTML --HtmlParser--> DOM --transforms--> DOM --Sanitizer--> HTML
                                                                         |
                                                       BlockBuilder --> List<Block> --> Compose / SwiftUI
```

- `render.markdown`: port of remarkable 2.0.1 with render-helper's options.
- `render.dom`, `render.sanitize`: DOM, xmldom-compatible parse and serialize, xss sanitizer.
- `render.transform`: port of render-helper's traverse handlers (links, images, iframes, text, mentions, tags, image proxy).
- `render.blocks`: native block model (`Blocks.kt`) drawn by the UI layers.

The HTML stages exist so every step can be compared byte for byte with `@ecency/render-helper`
(`tools/render`). Gate 1 runs the whole pipeline over a 500-post local corpus
(`node corpus.mjs fetch && node corpus.mjs render`, kept out of git) and must show cosmetic
mismatches only.

WebView is used only for third-party video players after the user taps a thumbnail.

## Custom rules in the 2.6.7 port

Every Ecency-specific rule of `@ecency/render-helper` and where the Kotlin port has it
(`render/methods` unless noted). Goldens: `TransformGoldenTest`; real content: the corpus run.

| Rule | Kotlin |
|---|---|
| App bylines and promo footers dropped before rendering (`cleanReply`): Partiko, Dapplr, LeoFinance, InLeo, Neoxian, First Context, StemGeeks, Bilpcoin, SportsTalkSocial, aeneas.blog, ProofOfBrain, Hypnochain, WeedCash, NaturalMedicine, MusicForLife, Truvvl, TravelFeed (.io and, 2.5.42, .com), dPorn, inji, Liketu, Liketu Speak (two-part match), Liketu Clips (2.5.42, two-part match), scrobble.life, Lumen, HiveSuite (2.5.42), old and new 3Speak footers (2.5.42: whole-line `▶ [Watch on 3speak.tv](https://3speak.tv/watch...)`), `[via apps from]`, a whole-line `[via Inbox]` byline in any case (2.5.57, #2179) | `CleanReply` |
| The `---` separator right before a scrobble.life, Lumen or (2.5.42) 3Speak byline | `CleanReply.removeBylineSeparator` |
| Ad and banner removal: D.Buzz promo link, hive.engage banners (two forms), Actifit app badges | `CleanReply.TAIL_REMOVALS` |
| Internal link rewriting for whitelisted Hive frontends (posts, profiles, topics, communities, `ccc`), author and tag chips, inert chips, external profile base | `AMethod`, `Traverse`, `Consts.WHITE_LIST` |
| Video and audio links to embeds or thumbnails: YouTube (shorts, start time), 3Speak video and audio, Vimeo, Twitch, Spotify, SoundCloud, Loom, BitChute, Rumble, Brighteon, Odysee (watch and embed), LBRY, archive.org, Skatehive, Skatehype, Truvvl, Aureal, BrandNewTube, Liketu audio, Twitter | `AMethod`, `IframeMethod`, `Consts` |
| Iframe allowlist with per-host embed paths | `sanitize/EmbedSrc`, `IframeMethod` |
| Image proxy (`/p/` base58, legacy sized URLs, srcset, format), image links promoted to images, IPFS | `ImageProxy`, `ImgMethod`, `AMethod` |
| Bare URL, `@mention` and `#tag` linkify, section anchors | `Linkify`, `Scanners` |
| SEO `rel` on external links, `dir="auto"` on blocks | `AMethod`, `Traverse` |
| Sanitizer whitelist (tags, attributes, classes) | `sanitize/SanitizeHtml`, `sanitize/Xss` |
| Summary and card image (the 2.5.51 card summary rewrite, `getPostBodyText`, is not ported: the app's summaries come from the blocks) | `PostBodySummary`, `CatchPostImage` |
| (2.5.44) YouTube start time as seconds or `1h2m3s`, each part and the total 7 digits at most, an invalid `t` falls back to a valid `start` | `Helper.extractYtStartTime` |
| (2.5.45, #1919) Render boundary: author link markers (`markdown-*` classes, render-helper's `data-*`) stripped and attribute names lower-cased before the transforms, every emitted element stamped with a per-render nonce the final sanitizer trusts, script/style/CDATA/comments kept out | `RenderBoundary`, `sanitize/SanitizeHtml` |
| (2.5.45) Author classes limited to the formatting set (`pull-right`, `text-center`, editor colours, ...), author ids namespaced `user-content-` with same-page links to them | `sanitize/AuthorAttributes`, `sanitize/SanitizeHtml`; the blocks keep the author's names (`BlockBuilder.authorId`) |
| (2.5.45) Embed allow list on every path, a path shape for every host, `canonicalEmbedSrc`, author sandbox reduced to the granted tokens, `<video poster>` through the proxy, images held to the proxy on the full render | `sanitize/EmbedSrc`, `IframeMethod`, `VideoMethod`, `sanitize/SanitizeHtml` |
| (2.5.45, #1920) Adjacent tag and mention runs linked in one pass; traverse depth cap 2,000 (deeper subtrees flattened to text); linear attribute pre-pass | `Linkify`, `Traverse`, `HtmlStringFixes` |
| (2.5.45, #2085) Raw-HTML attribute values decoded as a browser decodes them (`&times=` kept) | `HtmlStringFixes.removeDuplicateAttributes` |
| (2.5.45, #2092, #2093; 2.5.53, #2154) App render: entity placeholders never inside URLs; their delimiter a character the body does not hold, tabs expanded first, code given its entities back from the parser's code tokens | `EntityProtection` (`MarkdownToHtml.kt`), `Markdown.restoreCodeEntities` |
| (2.5.46, #2092, #2094) Markdown destinations decoded exactly once, escaped `\&` literal in links; bare image URLs end where `imageUrlEnd` says (query and suffix kept, `.icons`/`photo.jpg.html` not images, text after them stays) | `markdown/AmpPairing`, `Helper.imageUrlEnd`, `Linkify`, `AMethod`, `CatchPostImage` |
| (2.5.46) `insights` and `notifications` profile sections | `Consts.SECTION_LIST` |
| (2.5.46, #2095) A refused iframe's placeholder is not linkified | `Traverse` |
| (2.5.47, #2099, #2107) `tel:` and `web+` links kept as written; an href keeps only the schemes `a()` writes | `Consts.EXTERNAL_SCHEME`, `sanitize/SanitizeHtml` |
| (2.5.50) Chip classes only as whole tokens on in-site hrefs, author `rel`/`target` dropped, exact `html`/`head` wrapper strip | `AMethod`, `RenderBodyParser` |
| (2.5.53, #2154) Angle-bracket destinations (`[x](<url>)`, `[r]: <url>`) decoded once, as the plain form | `InlineRules.undecodedAngleDestination`, `CoreRules` |
| (2.5.53, #2155) A refused iframe on the sanitize-only path dropped with its fallback text and close; a bare image URL with a query drops an unbalanced trailing `)` | `sanitize/SanitizeHtml`, `Helper.imageUrlEnd` |
| (2.5.54, #2165) The in-site path guard rejects a zero-width space and only the delimiter this render chose | `AMethod`, `RenderContext.placeholderDelimiter` |
| (2.5.55, #2156 to #2160) A lone surrogate reads as U+FFFD; angle destinations and autolinks keep the author's spelling (plain form); app linkify reads the text its entities decode to; `HTTP://` hrefs kept, scheme lower-cased; the card reads angle image destinations and bare URLs with parentheses as the render does | `MarkdownToHtml`, `Helper.plainDestination`, `markdown/DecodedLinkify`, `sanitize/SanitizeHtml`, `CatchPostImage` |
| (2.5.55, #2167, #2169, #2170, #2174) WorldMapPin user and post links internal; card and body proxy the same percent-decoded image, escaped delimiters and `%25` stay escaped (legacy sized proxy paths still unwrapped); a refused iframe nested only in iframes and text dropped whole on the sanitize-only path | `Consts.WHITE_LIST`, `Helper.decodeDomImageSrc`, `CatchPostImage`, `sanitize/SanitizeHtml` |
| (2.5.56, #2176) The card reads the text the render's parser reads (cleanReply, leofinance and inleo links internalised, U+00A0, line separators and tabs as the block parser rewrites them) and finds a markdown image as the parser does: only spaces and newlines around the destination and title, nothing across a blank line, a title closed by its own quote, escapes in a plain destination resolved; an image with a line that may open a block, or a backslash before a space in a plain destination, is left to the render. Card and render share `plainDestination`, `uriNormalized` and `internalizeLeoLinks` | `CatchPostImage`, `Helper`, `markdown/BlockParser.parserText` |
| (2.5.57, #2178, #2179) `simpleMarkdownToHTML` reads a lone surrogate as U+FFFD, as the render does, instead of throwing; the card's markdown image pattern takes labels with brackets balanced two levels deep and backslash escapes (`\[` and `\]` are no brackets), skips an escaped `\![...](url)` (a link) unless its text holds a URL, and leaves to the render an image whose plain destination has a backslash and a stray `%`, a footnote definition or an ordered list marker of any length on a line inside it, or a label opening a deeper `[`; fast mode gives up on a first bare URL holding a lone surrogate unless a video poster comes first | `RenderHelper.simpleMarkdownToHTML`, `CatchPostImage` |
| (2.5.58, #2180, #2182, #2183, #2185, #2191, #2194) Every card lookup names the image the body shows, or defers to the render: one reading of a candidate (`candidateSource`) and of its proxy URL (`proxifySource`, a src already on the proxy kept as written); the `<img` scan reads the tag grammar in one pass (the first `src` decides, a dashed `src` or a tag across a line that ends its paragraph defers); a URL after a `](` that closes no label the scans read, an image the render drops for its length, anything unread before the first image, and a bare URL or poster in a context the page shows as text defer; the full lookup's regex tier takes only a markdown or HTML image with no poster before it. The body: `img` and `createImageHTML` share `bodyImageSources` (a bare and a markdown proxy URL render alike, a legacy `/p/` gets a sized srcset), an image link the proxy refuses stays a link, the legacy host swap escapes whitespace again, `decodeDomImageSrc` trims first, the summary reads a lone surrogate as U+FFFD. Upstream's `linear-linkify` wrapper has no port: the native linkify was already linear (`manyLinkedTokensInOneParagraphStayLinear`) | `CatchPostImage`, `ImgMethod.bodyImageSources`, `AMethod`, `ImageProxy`, `Helper.decodeDomImageSrc`, `PostBodySummary` |
| (2.5.59, #2195) An `<img` inside another tag's attribute is text the card leaves to the render; the render tier reads the rendered src once (no second entity decode) | `CatchPostImage.markInsideTags`, `matchHtmlImage`, `fromRender` |
| (2.6.0, vision-web#2232) A 3Speak video's thumbnail when the body has none: its `<author>/<permlink>` from the player address, the `json_metadata.image` choice (permlink match, then a 3Speak CDN image, then the first), the watch API address in its info form and the https thumbnail of its answer | `render/ThreeSpeakThumbnail` (`ThreeSpeakThumbnailTest`, fixtures from `generate-three-speak-fixtures.mjs`) |
| (2.6.1, vision-web#2291) A `<picture>`'s AVIF source asks the proxy with `format=match`, which may answer a size's first view in WebP; the WebP source stays pinned | `ImageProxy.pictureSources`, `bodyVariant` |
| (2.6.2) A `<video>` or `<audio>` file on the author's host asks nothing of it before play (`preload="none"`, with controls). The apps have no player for such a file: its text, or its address where it has none, is a link to it (`BlockBuilderTest.aMediaFileOnTheAuthorsHostIsALinkToIt`) | `sanitize/SanitizeHtml.holdThirdPartyMedia` |
| (2.6.3) One render has a budget for marks and inline notes; the lines of a long paragraph are replaced in place | `markdown/InlineRules.bounded`, `dom/Dom.kt` `replaceChild` |
| (2.6.4, vision-web#2317) A definition stands in the block of its term. A line without `>` goes on with the quote's paragraph and starts nothing, wherever it stands in the text. The quotes of one render share a budget (`BlockRules.MAX_LINES_AHEAD`) | `markdown/BlockRules.deflist`, `BlockRules.blockquote` |
| (2.6.5, vision-web#2324) Frames of the players `GONE_PLAYER_REGEX` names are links to the address their author wrote (`https:` before one that starts with `//`), read as every other link; a link to a DTube video stays a link with the text or picture it has. Links to Hive posts on `dapplr.in` open the post as before | `Scanners.isGonePlayer`, `IframeMethod`, `AMethod`, `sanitize/EmbedSrc` |
| (2.6.6, vision-web#2327) In the text of an HTML block a video's address ends where the address ends: words written directly against it stay, and each of several videos has its player, the pictures of the further ones loaded late. A tag keeps the first 100 attributes, and the sanitizer reads its first 200 words | `Traverse.kt` `TextMethod`, `ImgMethod`, `HtmlStringFixes.MAX_ATTRIBUTES`, `sanitize/SanitizeHtml.shortenedTag` |
| (2.6.6) The budget of one render counts links, uses of notes, code and tags too, and what a definition adds to the page; 2,000 uses of notes; no mark deeper than 20 links and notes. A document has a limit for tags without an end | `markdown/InlineRules.bounded`, `markdown/Token.kt` `Env.waste`, `dom/XmlDomParser` |
| (2.6.7, vision-web#2331) Links: a final slash is no part of the post, account or section an address names. An address with a comment behind `#` (`/@author/post#@reader/comment`) opens that comment, and is a card only when its text names it too. An address on a Hive site that names no post or account keeps its address as an outside link. A community link names one of the pages every community has, else its posts | `AMethod`, `Helper.addressedPost`, `Linkify`, `Consts.COMMUNITY_SECTION_LIST` |
| (2.6.7) Players: the start time of a YouTube link is in the player's address; a pasted YouTube player keeps its start, end and playlist; a Vimeo video that is not listed keeps the hash it needs; a Twitch player gets our site as its `parent`, and a clip or the directory is a link | `Helper.youtubeEmbedSrc`, `Helper.vimeoEmbedSrc`, `IframeMethod`, `Consts.TWITCH_REGEX` |
| (2.6.7) The text of an HTML block is shown as written (`&lt;b&gt;` stays that text), and the address of a picture in it is read with its `&` | `Traverse.kt` `TextMethod`, `Linkify`, `ImgMethod` |
| (2.6.7) The file of a `<video>` or `<audio>` can be in a `<source>`: the first one every browser plays, else the first | `VideoMethod.mediaSource`, `sanitize/SanitizeHtml` |
| (2.6.7) Kept from lists and tables: the first number (`start`), `colspan` and `rowspan` from 2 to 100, the side of a cell (`align`, also a markdown column's `:--:`), the `id` of an item, which a footnote's number jumps to | `sanitize/SanitizeHtml` |
| (2.6.7) `dir` on a heading, list, table, quote or code that reads the other way than what is around it. The blocks take their direction from their own text by the same rule, which leaves mentions out | `TextDirection`, `List<Block>.directed` (`BlockDirectionTest`) |
| (2.6.7) A cover in the metadata that is no address of a picture does not hide the picture of the body, in the card and in the picture loaded ahead of it | `CatchPostImage.metaCover`, `usableMetaUrl` |

Not ported from 2.6.7: `idScope`, which tells the ids of several texts on one web page apart. In the apps each text is its
own list of blocks, and an `#id` link jumps within it (`BlockAnchors`). An account's other pages on ecency.com (a recap)
open in place on the web only; for the apps upstream gives an outside link too.

RN app rules outside render-helper (`src/components/postHtmlRenderer`): `<center>` to `text-center`
and span flattening are in `BlockBuilder`; the waves image grid is `BuildOptions.waves`; the waves
trailing video needs no rule because video links are always their own block (last in the body
stays last); Speak voice posts are below.

## Speak voice posts

When `json_metadata.speak.audio_url` is JS-truthy (`PostMetadata.speak`, read as RN reads it: RN never
plays that URL), the app renderer (`RenderHelperPostBodyRenderer`) applies RN's two replacements to
render-helper's HTML (`SpeakAudio.stripBodyAudio`: every `<audio>...</audio>`, then every anchor whose
href is a `cdn.liketu.com` audio file; hand-written ASCII case-insensitive scanners, because a JVM or
Kotlin/Native class range cannot stand in for JS `[\s\S]` over surrogate pairs) and appends
`Block.SpeakAudio(streamUrl, durationMs, peaks)`, so posts, comments and waves all get the player under
the body. `duration_ms` counts numeric strings, as JS `> 0` does; non-numeric `waveform_peaks` entries
are skipped (RN would draw NaN bars). Goldens: `tools/render/generate-speak-fixtures.mjs` (RN's
expressions run on render-helper output, emoji and backtracking cases, 400 seeded combinations),
`SpeakAudioTest`.

The player follows RN's `SpeakAudioPlayer` (`SpeakPlayerState`, `SpeakAudio`, `SpeakPlayback` in shared
code): a 40pt `$primaryBlue` play button, a 34pt waveform of `waveform_peaks` (bars at least 1.5 wide,
2 apart, at least 3 high, played bars blue, others `$borderColor`; a 4pt progress track without peaks)
that seeks on tap, and `m:ss` (the duration until the first play). The stream is
`https://ecency.com/api/speak-audio?author=..&permlink=..` (transcoded AAC) and exists only while the
clip plays: pausing releases it, resuming seeks back, a tap before the first play starts there, the end
rewinds, an error (also one reported while opening) returns to a paused, tappable state, and starting
a player pauses the one playing.

Players belong to the screen, keyed by stream URL (a newer render of the same clip refreshes its peaks
and duration): Android keeps them in the screen's stack entry (`SpeakPlayers`, given to
`ProvideSpeakPlayers` by the post and waves screens), iOS in the screen's state (`.speakPlayersScope()`
on the post, waves and demo screens). A playing clip keeps playing while its row scrolls off and back,
as RN keeps the body mounted; Android polls progress only while the row is on screen and catches up on
return. Everything stops, keeping its place, when the app pauses (Android `ON_PAUSE`, iOS scene not
active; RN `playInBackground={false}`), when the system pauses playback (audio focus lost, headphones
unplugged, an iOS interruption), when a dictation starts and when the screen leaves: popped, covered by a pushed screen (after
the pop the clip resumes from where it paused; RN would keep a covered screen playing) or left by a tab
switch. Bodies without a screen scope (editor preview) own their player per row.

The body cleanup is linear: the anchor scanner builds its "next `>`, quote, host, extension, `</a>`"
tables once, so a hostile body cannot make it slow (V8 runs the same expressions in milliseconds;
`SpeakAudioPerfTest.stripStaysFastOnPathologicalBodies`).

Android: Media3 ExoPlayer with speech audio attributes, audio focus and pause on headphones unplugged
(`SpeakAudioPlayer.kt`, tests `SpeakPlayerTest`). iOS: AVPlayer with the `.playback` session in
`.spokenAudio` mode, activated on play and released with `.notifyOthersOnDeactivation` when the last
stream goes (also a stream dropped without a release) (`SpeakAudioPlayerView.swift`, tests `SpeakPlayerTests`, `RendererDemoUITests`). Difference:
no lock-screen now-playing controls (RN registers them on iOS only to activate the audio session, which
the native player does directly).

## UI parity checklist (from the RN renderer, `src/components/postHtmlRenderer`)

Text
- Base: 16pt, `$primaryBlack`, not selectable. Long-press a paragraph opens the copy sheet with its plain text.
- Paragraph margins 6 top and bottom, 0 inside list items. List items margin-bottom 12.
- Headings h1 to h6: 24, 20, 18, 16, 15, 14pt, bold.
- Blockquote: 5px left border, 5px left margin and padding, `$darkIconColor`.
- Inline code: `$darkIconColor` background, editor font.
- Classes: `text-center` (also `<center>`), `text-justify`, `phishy` (red), `data-align` left, center, right. `pull-left` and `pull-right` are not honoured today.
- Spans are flattened (classes dropped).

Links (tap targets)
- `markdown-author-link`: inline chip with avatar and `@name`. Post: quick profile sheet. Comment: profile screen.
- `markdown-tag-link` and `markdown-community-link`: `#tag` chip. Community goes to the community screen, other tags to tag results (`data-filter`).
- `markdown-post-link`: post screen. With `data-is-inline="true"` it is a preview card instead.
- `markdown-external-link`: link sheet (copy, in-app browser after warning, open externally). `hive://` and `ecency://` go to the link processor. `mailto:` and `tel:` show the same sheet, then the mail or phone app opens. Waves URLs open the post screen.
- `markdown-video-link` and YouTube links: video thumbnail (`img.video-thumbnail`, else first metadata image), 16:9, play button. 3Speak uses 4:3 contain and `layout=mobile`.
- YouTube in posts plays inline; elsewhere it opens the player sheet.

Images
- Rounded 8, cover, placeholder `$primaryLightBackground` until loaded.
- Initial height from `metadata.image_ratios` when the proxied URL matches, else 16:9. After load: natural size, capped at content width, never upscaled.
- Inside a table cell: width = content width / cells in the row.
- Tap opens the gallery over every body image in document order. An image inside a link follows the link.
- GIF badge; GIFs animate only while visible in feeds.
- "Show images" off: placeholder of the same size, tap reveals. Bytes are never fetched while hidden.
- Waves: two or more consecutive images become one image set, drawn as a swipeable 16:9 carousel (#3787; RN drew a half-width 4:3 grid); a trailing video becomes a thumbnail under the body.

Tables
- Header cells bold 14pt on `$darkIconColor`, body cells on `$tableTrColor` with 0.5 `$tableBorderColor` borders, padding 10, centered.
- Beyond RN, as the web: a cell with a side of its own (`align`, a markdown column's `:--` or `--:`) has its text there. A
  cell over several columns (`colspan`) takes them. Below a cell over several rows (`rowspan`) stand empty cells, so what
  follows stays in its column (`TableGrid`, `MAX_EMPTY` of them in one table); neither app draws one cell over two rows.
- More than 3 header columns: horizontal scroll, each column at least content width / 3 - 12.
- A row is as tall as its tallest cell is drawn, whatever that height is, and a small picture keeps it low (Android
  `TableRow` measures each cell once and draws the boxes over the row; iOS `Grid`).
- Beyond RN, as the web: every column is at least as wide as its longest word plus the padding (a browser's min-content),
  so a word never breaks in the middle ("Infrastructur e"); capped at the content width, so a long link still wraps. A
  narrower table gives that column its width and shares the rest; one whose words need more than the content width
  scrolls too, except for one word that cannot fit even a full-width column (a link beside short labels): its column
  takes what the others leave, if that still fits the column's other words and any cell spanning it, and the link wraps,
  as before.
- Words break where the drawn text can: at spaces (a no-break space joins its words) and around each Chinese, Japanese
  or Korean character (closing punctuation stays with the character before it, opening with the one after). A long
  link in a spanning cell wraps there and needs only the room of the cell's other words. A word in a quote or list also needs the 45 or 30 per level they take from the cell, a details
  summary its chevron (24) and bold. A cell with
  an image, code, a video or a nested table needs at least content width / 3 - 12 (code and a post card at least 90, a
  nested table 130), and the same 45 or 30 per level around it. A short row's last cell spans the
  columns it lacks, and its words need those columns together, not the first one alone; a picture or table in it is
  still no wider than the body.
- A table in a place narrower than 110 (a readable column, its padding) is laid out for 110 and scrolls.
- A table of more than `BlockBuilder.MAX_COLUMNS` (50) columns goes on in another one below it.
- Shared `TableLayout.layout` picks the widths from the words each platform measures as drawn (header 14 bold, headings
  at their size, a word partly in code with each part in its font, `@user` / `#tag` as their pill): every distinct word
  of a column up to 40 and the 16 longest of each style beyond (`candidates`), plus 2 so pixel rounding never leaves a
  word 1 px short; iOS keeps the result per table (one for all parts of a long one). Tests: shared `TableLayoutTest`, `TableGridTest`, Android
  `PostBodyTest.aTableColumnIsAtLeastAsWideAsItsLongestWord`, iOS
  `RendererDemoUITests.testAWideTableShowsItsRowsWholeAndFitsItsLongestWord` (which also checks the sideways table
  is as tall as its rows: iOS clipped the header and last rows when a cell wrapped).

Embeds and audio
- Iframes: 3Speak and all comment embeds as thumbnails; other post iframes in the player.
- Speak audio (`metadata.speak.audio_url`): native player row with waveform, seek on tap, one active player at a time; inline audio tags are dropped.

Comments differ only in width (`window - 68`, minus 44 past depth 2), video thumbnails instead of inline players, a paragraph tap that toggles the comment menu, and low-rated comments hidden behind a reveal button.

### Room for text (`BodyRoom`)

Text in a post, a comment or a wave keeps at least 90 dp or points (`BodyRoom.LEAST`), whatever it stands in. Both apps ask
the shared `BodyRoom`:
- A quote (45) or a list's marker box (30, a number of three digits or more takes what it needs) is drawn as long as 90 is
  left inside. If not, what it holds stands in the room around it: a quote without its bar, a list item with its marker in
  front of its text. In a body 328 wide that is the sixth quote or the eighth list, in one 196 wide the third quote.
- A table's columns are as wide as what is in them needs, so in a cell the frames go by the width of the page, less the
  padding (`TableLayout.Result.room`).
- A reply is moved in by its level only as far as its text keeps that width (`BodyRoom.indent`): in a narrow window by less.

Tests: shared `BodyRoomTest`, `TableLayoutTest`, and `NestedBodiesTest` / iOS `NestedBodiesTests`, which draw everything a
body holds inside each other at the widths of a post, a wave and a third level reply.

## HTML to blocks (`BlockBuilder`)

`BlockBuilder.build(html)` / `build(html, BuildOptions(waves, metadataImages, proxyBase))` (or
`fromDocument(document[, options])`) turns render-helper's final HTML (`renderPostBody(body, true,
false)`) into `List<Block>`. It parses with the xmldom port, falls back to render-helper's repair
path, then to `LenientHtml` (a stack-based tree builder that keeps links and images); it never
throws. `LenientHtml` finds tags with an iterative scanner in linear time (no regex recursion per
attribute, which overflowed the stack near 20,000 attributes and crashed Kotlin/Native) and keeps
the first 256 attributes of an element (#3613, `LenientHtmlTest`). `BlockText.of(blocks)` gives the visible text (copy actions, fidelity tests).

Rules:
- Whitespace collapses as a browser displays it: runs become one space (the first space of a run
  keeps its element's marks and link), none at the start or end of a line. `pre` keeps its text,
  minus one leading and the trailing newlines.
- Block elements inside inline ones (a `div` inside `b`, an `h2` inside `p`) end the current
  paragraph; marks, link and heading level carry into the inner blocks.
- Images are always blocks: an image in the middle of text splits the paragraph.
- Paragraphs with no visible text are dropped; trailing line breaks are trimmed.
- Unknown tags contribute their children. Past an element depth of 120 the walk goes on
  iteratively without adding marks or styles, still keeping text, breaks, block boundaries, links,
  images, preview cards and embeds. So does what lies in more than `MAX_LEVELS` (20) quotes, lists,
  tables, `<details>` or aligned parts inside each other: each level is a view inside a view, and
  Markdown nests 10 at most.
- Top-level containers are flattened so the lazy list stays lazy: their text blocks already carry
  the style, other blocks keep a one-block `Container` only when they need its alignment.
- `waves = true`: two or more consecutive image-only `<p>` (whitespace between) become one
  `ImageGrid`, at any depth (the RN app's regex runs over the whole body).
- `metadataImages`: thumbnail fallback (proxied) for video links without `img.video-thumbnail`,
  for iframes and for `<video>`: the first metadata image, as the RN app uses; a 3Speak player the one
  render-helper 2.6.0 `pickThreeSpeakThumbnail` picks (`ThreeSpeakThumbnail.pick`), the first when the proxy
  refuses that one.

### Long blocks in parts (`BlockParts`)

A body's top-level blocks are drawn as they come on screen, but each of them in one go. `BlockParts.of(blocks)`
therefore cuts a quote, list, table or wrapper that holds more than about 120 lines (`MAX_WHOLE`; a picture, video or
card counts 16, a chip 1) into parts of about 40 (`PART`), each a top-level block of its own. It runs where a body is made
for a screen (`AppEnvironment.renderBody`, the editor's preview); Select text and the card texts read the whole blocks.
Nobody sees the parts:
- `Block.Cut` names the edges where a quote, list or table goes on in the part before or after it: no margin there. The
  numbers go on (`ListBlock.start`), and an item that is cut itself (text, lists and quotes in it) keeps one marker.
- The parts of a table share a `Table.Whole`: the columns of the whole table (`TableLayout.columns`, found on the render
  thread) and one sideways scroll (Android one `ScrollState`, iOS `TableParts`, which moves their scroll views together).
- A table row is never cut below 300 (`MAX_ROW`). A longer one, such as a whole post in one row of a layout table, goes on
  in rows below it.
- An `#id` link jumps to the part that holds the place.
- Tests: `BlockPartsTest`, `LongBodyTest`, Android `BodyPartsTest` and iOS `BodyPartsTests` (a block in parts is drawn
  pixel by pixel like the whole one).

What is not lazy draws at most `BlockParts.PORTION` at once: 600 lines, or 37 pictures (an ordinary comment has a few dozen
lines).
- Android: a comment or a wave is one row of its list. A longer one shows its start and "More", which opens its own page
  (`PostBody(onMore)`), where the body is lazy. iOS draws both as they are scrolled.
- An opened spoiler (`DetailsView`): on Android each "More" adds a portion, on iOS a longer one is lazy.
- The editor's preview is lazy like the post screen.
- Tests: `BodyPartsTest`, `Gaps2FlowsTest.aVeryLongCommentShowsItsStartAndMoreOpensItsPage`,
  `WavesFlowsTest.aVeryLongWaveShowsItsStartAndMoreOpensItsThread`, `EditorFlowsTest.aLongPostIsPreviewedToItsEnd`, iOS
  `BodyPartsTests.testALongSpoilerIsDrawnAsItIsScrolled`.

### Safety (`SafeTarget`)

render-helper keeps authored `data-*` attributes, so every target is validated in one place. An
invalid value never drops text: the anchor's text stays, without a link (a chip becomes text).
- External: `http`/`https` with a host only, never one with a user name or a backslash behind the host. `hive://` and
  `ecency://` become `LinkTarget.AppUri` (new): the app's link processor handles them and must confirm any signing
  operation. `mailto:` with an ASCII address (100 characters at most, 500 with its subject and the rest) and `tel:` with digits and separators become `LinkTarget.Contact`.
  `javascript:`, `data:`, `web+...:`, `//host`, `#frag`, relative paths: no target.
- Author: Hive account rules (3 to 16 chars, dot segments of 3+ that start with a letter, end
  alphanumeric, `[a-z0-9-]`, no `--`). Tag: lower-cased `[a-z0-9-]{1,40}` (render-helper links
  hashtags as `#[-a-z\d]+`). Filter: `[a-z_]{1,24}`, else dropped. Community: `hive-` + digits.
  Permlink: `[a-z0-9-]{1,256}`. YouTube id: `[A-Za-z0-9_-]{11}`; start time clamped to >= 0.
- Post preview cards (`data-is-inline="true"`) need a valid author and permlink (after the
  anchored `#@a/p`, read from `data-href` too since render-helper cuts it, and `?query` handling);
  `href` kept only when http(s).
- Embeds (iframes, video links, `<video>`): the player URL must pass render-helper's
  `EmbedSrc.isAllowedEmbedSrc`. A video link with neither an allowed player nor a valid YouTube id
  shows its label text only. An iframe, `<video>` or `<audio>` of another host is a link to it (RN dropped them), and
  nothing is asked of that host before a tap.
- Images: `http`/`https` only. Thumbnails and posters must already be served by the image proxy
  (`images.ecency.com`, `i.ecency.com` or `proxyBase`); others are dropped for the metadata
  fallback, so the reader's device never fetches an author-chosen tracking URL. The address the apps
  load for an image block (`ImageProxy.bodyVariant`) is one address on the image server that serves it.

| HTML | Block / Inline | LinkTarget on tap |
|---|---|---|
| `p`, `section`, `article`, other plain blocks, text directly in `body`/`div`/`td` | `Paragraph` | |
| `h1`..`h6` | `Heading(level)` | |
| `strong` `b` / `em` `i` `cite` / `del` `s` `strike` / `code` `kbd` / `sub` / `sup` / `u` `ins` / `mark` | `Text` marks Bold / Italic / Strike / Code / Sub / Sup / Underline / Highlight | |
| `span` and unknown inline tags | flattened into the surrounding text | |
| `br` | `LineBreak` | |
| `a.markdown-author-link` whose text is `@data-author` | `Mention(author)` chip | (chip) `Author` |
| `a.markdown-author-link` with other text | `Link` | `Author(data-author)` |
| `a.markdown-tag-link` whose text is `#data-tag` (any case) | `Tag(tag, data-filter)` chip | (chip) `Tag` |
| `a.markdown-tag-link` with other text | `Link` | `Tag(data-tag, data-filter)` |
| `a.markdown-community-link` | `Link` | `Community(data-community, data-filter)` |
| `a.markdown-post-link` `data-is-inline="true"` (no image inside) | `PostPreview(author, permlink, data-href, card)` (`card`: `links_meta` text); after `MAX_CARDS` in a body a `Link` | `Post` (card) |
| `a.markdown-post-link` otherwise | `Link` | `Post(author, permlink)`; anchored `#@a/p` and `?query` handled as linkDataParser; invalid: `External(data-href)` |
| `a.markdown-external-link` with `data-youtube` | `Link` | `Youtube(id, parseInt(data-start-time) or 0)` |
| `a.markdown-external-link`, `a.markdown-witnesses-link`, `a.markdown-proposal-link` | `Link` | `External(data-href)` or `AppUri` |
| any other `a` with `data-href`/`href` (e.g. `markdown-profile-link`) | `Link` | `External(href)` or `AppUri` |
| `a` without a (valid) target | its text | |
| `a.markdown-video-link` (also `-youtube`, `-speak`, `-vimeo`) | block: `Video(embedUrl, thumbnail, youtubeId, startSeconds)`, then any label text; embed = `data-embed-src`, else `data-video-href`, else inner iframe/first child `src` | `Youtube` or `Video` |
| `iframe` | `Video(src, metadata thumbnail, youtube id from /embed/, start)`; one with a playlist or an end plays by its address; another host a `Link` | `Youtube` or `Video` |
| `video`, `audio` (`src` or `source`) | `Video` only for an allowlisted player, with its fallback text; else that text, or the address, as a `Link` | `Video` or `External` |
| `img` | `Image(src, alt)` (an empty alt, which reaches the builder as a bare `alt` or as `alt="alt"`, is none); `link =` the anchor's target only when the image is the anchor's single child (else the gallery, as RN) | link, else gallery |
| `center`, `div.text-center` | `Container(align Center)` | |
| `div.text-right` | `Container(align End)` (the RN app ignores it) | |
| `div.text-justify` | `Container(justify)` | |
| `div.phishy` | `Container(phishy)` (red text) | |
| `data-align` left/center/right on `p`, `h*`, `div` | style on the text blocks; a `Container` when the element holds images or embeds | |
| `div.pull-left`, `div.pull-right`, plain `div` | transparent (not honoured, as in the RN app) | |
| `blockquote` | `Quote`; `rtl` where it reads the other way than what is around it, also of a list and a table | |
| `ul` / `ol` (`start`), `li` | `ListBlock(ordered, start, items)`; an item's `id` is an `Anchor` in it; content between items joins the item above; a lone `li` is a one-item list | |
| `table`, `thead`/`tbody`/`tfoot`, `tr`, `th`/`td` | `Table(rows)`, `Cell(header = th, align, span)`, one more for each `MAX_COLUMNS` columns; stray content in a row becomes a cell; outside rows it ends the table and later rows start a new one (document order kept) | |
| `details` / `summary` | `Details(summary, blocks)` (summary only as first child; render-helper's sanitizer strips both today) | |
| `pre` | `Code(textContent)` | |
| `hr` | `Rule` | |
| `script`, `style`, `source`, ... | dropped | |

Classes that need no rule: `img.markdown-img-link`, `img.no-replace`, `span.markdown-video-play`,
the `markdown-video-link-*` provider variants, `div.unsupported-iframe` (its text shows).

Differences from the RN app, on purpose: a named author/tag link keeps its text (RN replaced it
with an `@name` chip); `href`-only anchors open the link sheet (RN did nothing); `text-right`
aligns; unsafe targets are not tappable. Chips get surrounding spaces in both renderers, as RN.
Not done here: the waves trailing-video extraction (not needed, video links are blocks), the
3Speak `layout=mobile` rewrite (at tap, in the UI), YouTube portrait sizing, cards for a post link
without any author (RN would draw a card that does nothing on tap).

`Blocks.kt` additions: `LinkTarget.AppUri(uri)`. No other fields: render-helper's sanitizer strips
image sizes and task-list markup.

### Tests

- `BlockBuilderTest` and `BlockSafetyTest` (common: Android host and iOS) run on real
  render-helper output for synthetic markdown (`BlockInputs.kt`, from
  `tools/render/generate-block-inputs.mjs`, which also writes the demo post `SampleHtml.kt`).
- Text fidelity is a word-sequence comparison (case-insensitive). The expected words come from
  htmlparser2 (`tools/render/block-words.mjs`, independent of the Kotlin parser): committed for the
  synthetic inputs, and `node block-words.mjs corpus` writes `corpus/words.jsonl` for the corpus.
  Joined, split, lost or reordered words fail. `TextFidelity.diff` applies the same rules on the
  Kotlin DOM (iteratively) for hand-written snippets.
- `BlockCorpusTest` (Android host only) runs the local 500-post corpus when
  `tools/render/corpus/expected.jsonl` exists, and writes `shared/build/reports/block-corpus.txt`.
## Status per platform (renderer side, synthetic blocks)

Android = Compose (`androidApp/.../render`), iOS = SwiftUI with TextKit paragraphs (`iosApp/EcencyApp/Render`).
"Done" means implemented and checked on the emulator or simulator in light and dark mode; tests are
named where they exist (`PostBodyTest`, `PostRenderTests`, `RendererDemoUITests`, shared `BlocksTest`).

| Item | Android | iOS | Notes |
| --- | --- | --- | --- |
| Base text 16pt, `$primaryBlack`, not selectable | Done | Done | Line height: Android 1.32x (RN Android keeps font padding), iOS natural. |
| Paragraph margins 6, 0 in list items | Done | Done | |
| Headings 24 to 14, bold, UA margins (.67em to 2.33em) | Done | Done | |
| Lists: 1em margins, trimmed at item edges; marker box 30; li 12 apart; disc, circle, square | Done | Done | Matches RNRH `enableRemove*MarginIfNested`. |
| Blockquote: 5 margin, 5 `$darkIconColor` border, 5 padding; 1em top and bottom, 30 right | Done | Done | RN sets only the border color; quote text stays `$primaryBlack`. |
| Inline code background | Done | Done | Uses `$darkIconColor` at 50% (RN: 100%). |
| `text-center`, `data-align` | Done | Done | |
| `text-justify` | Partial | Done | Android justifies, except paragraphs with chips (Compose places inline content at the unjustified offset); RN Android never justifies. |
| `phishy` red | Done | Done | |
| `@user` chip: hairline `$iconColor` pill, 18 high, 12pt link label, round small avatar | Done | Done | Placeholder disc until the avatar loads. iOS draws the chip into an `NSTextAttachment` image and redraws once `AvatarCache` has the avatar. PostBodyTest, PostRenderTests. |
| `#tag` chip | Done | Done | |
| More than 100 chips in one paragraph | Links | Links | Beyond RN: past `MAX_PARAGRAPH_CHIPS` (shared `chipsCapped`) every `@user` / `#tag` of the paragraph draws as a link with its text and still opens its target. A post tagging 2,257 accounts in one paragraph held the iOS main thread for seconds laying out the chip attachments (2.4 s in `PostRenderTests.testAParagraphTaggingThousandsDrawsThemAsLinks`, 58 ms as links; 100 chips take 7 ms). Tests: shared `ChipCapTest`, Android `SelectTextFlowsTest.aParagraphTaggingThousandsDrawsThemAsLinks`. |
| More than 500 styled pieces in one paragraph | First 500 | First 500 | Past `MAX_PARAGRAPH_STYLES` (shared `drawnInlines`, which both apps ask) the later bold, italic, code or otherwise marked pieces of the paragraph draw as plain text; links stay links. Tests: shared `ChipCapTest`, Android `SelectTextFlowsTest.aParagraphDrawsALimitedNumberOfStyles`. |
| More than 100 links in one paragraph | Tap handler | n/a | Past `MAX_PARAGRAPH_LINKS` (`InlineText.kt`) a paragraph's (or `<details>` summary's) links are link-coloured text with a plain `link` annotation, and `linkTaps` opens the one under a tap through the text layout: only inside that character's box (no link from a centred line's margin or the next link's edge), not after a long press, and any other tap still reaches the paragraph tap or clears a selection. Compose restyles the whole text and measures each `LinkAnnotation`'s shape once per link on the main thread, so the links past the chip cap froze 4.0.2 on such posts (#3809). These links are not separate TalkBack nodes. iOS links are text attributes and need no cap. Tests: Android `SelectTextFlowsTest.aParagraphTaggingThousandsDrawsThemAsLinks`, `PostBodyTest.pastTheLinkCapATapOpensTheTappedLink*`. |
| Link taps map to `LinkTarget` | Done | Done | iOS resolves taps itself (TextKit hit test, custom attribute), never via UIKit link handling. |
| Paragraph long-press gives plain text | Done | Done | Shared `plainText()`. PostBodyTest, RendererDemoUITests. |
| Images: rounded 8, cover, `$primaryLightBackground` until loaded, natural size capped | Done | Done | `metadata.image_ratios` initial height: not yet (needs metadata in the block model). |
| Image tap opens gallery with every body image in order | Done | Done | Shared `imageUrls()`, computed only on tap. Images inside links (they follow the link) and hidden, unrevealed images are left out. |
| GIF badge | Done | Done | Android: Coil animated decoder registered in `MainActivity`. iOS: ImageIO frames into an animated `UIImage` in a `UIImageView`. GIFs animate always; pausing off screen in feeds is not done. |
| "Show images" off: same-size placeholder, tap reveals one image | Done | Done | `PostActions.showImages`; reveals are session scoped by URL (`RevealedImages`). Body images, wave grid tiles and video thumbnails are never fetched before the tap (video keeps its play button). Tests count requests on both platforms. |
| "Show images" off: chip avatars | Fetched | Fetched | Deliberate: RN's UserAvatar ignores the setting too. Revisit as a product decision. |
| Tables: header bold 14 on `$darkIconColor`, cells `$tableTrColor`, 0.5 borders, padding 10, centred | Done | Done | |
| Table scrolls sideways above 3 header columns | Done | Done | |
| Table column at least its longest word (web min-content, beyond RN) | Done | Done | `TableLayout` |
| Dark theme | Done | Done | `PostTheme.Dark` / `.dark` from the system setting, background `$primaryBackgroundColor`. |
| Video thumbnail 16:9 (3Speak 4:3), play button | Done | Done | Inline YouTube player in posts: not yet. |
| Post preview card | Done | Done | Title, summary and thumbnail of the linked post, read when the card shows (`PostLinkCards`, #3705); the linking post's `links_meta` text until then. See README "Post link cards". |
| Details / spoiler | Done | Done | iOS summary is plain text (chips not separately tappable). |
| Very long comment or wave | Start and "More" | Done | Beyond RN, which drew all of it at once: see "Long blocks in parts". |
| Waves image grid | Done | Done | Switched on for wave bodies in #3787 (it had been ported but never used), drawn as a carousel; hidden mode: one placeholder for the set. |
| Speak audio player | Done | Done | See "Speak voice posts". The renderer demo ends with a sample player (no stream). |
| Comment mode (narrower width, paragraph tap toggles menu, low-rated reveal) | Not started | Not started | |
| Right to left: the body, and a quote, list or table in it, in the direction of its own text | Done | Done | README "Localization", RTL. Android `RtlLayoutTest`, iOS `RtlLayoutTests`. |
| Links and chips reachable by screen readers | Done | Done | Android: each LinkAnnotation and chip is its own clickable semantics node. iOS: one text per paragraph plus a VoiceOver custom action per link and chip. |
| System text size | Done | Done | Android: sp text, chips grow with the label. iOS: Dynamic Type through UIFontMetrics, chips grow, caches keyed by size category. |
| Chip long-press | Done | Done | Copies the paragraph (does not navigate). |
| Avatar URL only for valid Hive account names | Done | Done | Shared `isHiveAccountName()`; otherwise the chip has no avatar. |
| Image loading cost (iOS) | n/a | Done | `ImageLoader`: one fetch per URL (shared in-flight task), failures remembered 60 s, decoded images cached by URL and pixel width, decode off the main thread downsampled to display width, animated frames capped at 24 MB. Paragraph text and heights cached across row recycling (`PostTextCache`), chip images cached (`ChipAttachment.images`). Android relies on Coil's memory and disk caches. |

Preview app switches: Android `adb shell am start -n app.esteem.mobile.android/com.ecency.app.MainActivity --ez showImages false`;
iOS `xcrun simctl launch <udid> app.esteem.mobile.ios -showImages NO` (and `-skipBlocks N` to start lower in the sample).
Extra sample blocks for these checks live in `RendererSamples.extras` (GIF, five-column table, justified text, chips, spoiler, a table with sides and spans, an Arabic quote and list).
