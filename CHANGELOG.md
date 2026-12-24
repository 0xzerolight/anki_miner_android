# Changelog

All notable project changes will be recorded here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and releases will use semantic versioning once a public version exists.

## [Unreleased]

## [2.4.0] - 2026-12-24

### Added

- **The Sentence Rule goes up to i+2 and i+3 (Settings -> Sentences).** A word is mined only from a sentence with at most two, or three, unknown words, itself included, and each unknown word of such a sentence can get its own card. Whitelisted words are still mined, and i+1 works as before.
- **`.lrc` lyrics files can be picked in the Video, Audio and Reading tabs.** Mine a song from its audio file and its lyrics.

### Changed

- **The mining engine is updated to desktop Anki Miner 3.15.0 (desktop `4d4e0826e`).** The entries that follow are what it changes in mining and on the cards.
- **Korean runs on Kiwi 0.26, and its language data has to be downloaded again (about 98 MB).** Until then Korean mining is refused with the download hint; the button is in Settings -> Language. More words come out whole: 좋아하다, 물어보다, 도와주다 and 알려지다 are one card each, 그랬어 mines 그러다, and 대박 is one word. 신나다, 잘생기다 and 오래되다 get one card where the dictionary lists the whole word, and words after a contraction such as 공짜야 are no longer lost.
- **The Korean dictionary download is KRDICT 2.0.0.** Korean cards read both builds, so an installed 1.0.0 copy keeps working and is not downloaded again. 學校 is carded as 학교, 하다 opens on "do", and a variant spelling such as 케찹 shows the entry it stands for.
- **Turkish runs on zeyrek 1.1.0.** It knows more words and reads more forms, so some card fronts change: `karşılaştık` mines `karşılaşmak` (was `karşı`), `deyince` mines `demek`, `omuza` mines `omuz`, and `dışarı` is mined. `olmadıklarını` mines `olmak`, not the adjective `olmadık`. Nothing has to be downloaded; the engine ships in the app, trimmed to the data morphology reads.
- **New cards embed only the dictionary styling their definition uses.** A Jitendex definition field drops from about 18 KB to between 6 and 11 KB and looks the same. Cards made earlier keep their size.
- **A new install opens on the Dark theme.** It used to follow the device's light or dark setting. An existing install keeps its look; Settings -> UI -> Theme mode changes it.
- **Layout and readability pass over every screen,** from a review of 156 screenshots in both themes at three text sizes.
  - Video, Audio and curation: Retry on the preview-failure panel is readable in the Light theme; the pinned curation header and the clip trim slider keep their width on narrow phones and at large text; the subtitle offset label is no longer cut; the timing overlay marks the selected line; source rows, candidate rows and the Choose and Replace buttons line up.
  - All three mining tabs: a failed Undo shows its error above Mine instead of off screen; a curation search or filter with no match says so.
  - Reading: the paste field clears with an X.
  - Settings: the dictionary panel's Remove button, the "settings not saved" banner's Retry, checkbox labels, resource warnings and dropdown labels no longer get cut or overlap at large text; field labels no longer collide with the text above them; collapsible headers show an open/close mark; the Language page's download note lines up; the Diagnostics and UI pages use the same text styles as the rest.
  - Setup and navigation: the readiness notice scrolls; the wizard says why a language download failed; the readiness screen's main action looks like one in the Light theme; the Running and Review badge no longer covers its tab icon; long app bar titles wrap; the wizard progress bar is visible in the Light theme; the notices page has one heading level per document.

### Fixed

- **Japanese: names are no longer carded as words.** A name the tagger reads as an adjective stem (ハク様, 広ちゃん, きよさん) no longer becomes a card for that adjective, a katakana name the file calls with さん or 様 stays out wherever it appears, and a kana name before a name suffix no longer gets a verb card.
- **Japanese: よりによって is mined as one word,** not より + によって.
- **A long word review no longer ends with no cards.** The run's temp folder was made before parsing and sat empty during Word Curation; a cleaner that removed it made every clip and picture fail. It is now made after the review.
- **Two tags that come out as the same text no longer make a run create no cards.** The duplicate is dropped before the notes are sent, on both sides of the AnkiDroid seam.
- **A note whose text AnkiDroid normalises on save no longer stops the run** with its card left in the wrong deck. The readback compares the text the way AnkiDroid stores it.
- **Device speech keeps working through a long run.** Once a run's spoken clips passed 48 MiB, every later card was created without its audio.
- **A device voice named with a three-letter language code is found.** It was reported as missing.
- **Manga archives zipped by macOS Finder show their pages in Word Curation,** and a self-contained Mokuro archive with legacy-encoded file names can be mined.
- **A reading file edited after it was picked can be mined again** without picking it a second time.
- **Word Curation's line expansion previews the card that is mined.** The cue list ignored the run's opening and ending skip ranges.
- **A WebVTT file that starts with a byte-order mark passes the timing check,** as it already passed the run.
- **The preview's play button restarts playback after the end of the file.**
- **Restoring a settings file keeps dictionaries, frequency lists and pitch sources switched on** when one was updated since the backup, or when two saved entries could claim the same slot.
- **Loading a settings file re-checks its note type,** so mining is no longer stuck on "Choose note type" or shown a stale "verified".
- **A v1.x settings file can no longer store an inverted frequency band,** after which every ranked word was dropped.
- **An invalid subtitle replacement is refused even while the pattern field is empty.** It used to switch the built-in subtitle cleanup off in every run.
- **A known-words database left mid-write by a killed process no longer blocks startup.** It is recovered when the app opens.
- **Damaged pitch data can be replaced from the notice that asks for it.** The import was refused while startup was failed.
- **One malformed publisher link no longer fails the whole dictionary update check.**
- **A word list picked while another import is still starting is no longer dropped,** and Retry after a failed word-list removal removes the list of the language it was started in.
- **Going over the 2000-card limit on an earlier curation page shows the limit,** not "Python did not accept the curation page response".
- **With a sentence-first note type, one sentence over 4096 characters skips that card** instead of failing the whole batch.
- **The audio-track picker no longer says "no Japanese track" in every mining language,** and the missing-fields guidance says to remap the fields instead of importing a Japanese note type.
- **Sharing a `.txt` file to Anki Miner says to choose the file in Reading.** The app opened and did nothing.
- **A retried Korean data download refreshes the Language page** when Korean is already the mining language.
- **A run that made one card reads "Undo (1 note)",** not "1 notes". The confirmation and the "Undone" line follow the count too, in every interface language with a singular.

## [2.3.0] - 2026-11-29

### Added

- **Three Japanese grammar switches (Settings -> Word filters -> Grammar).**
  - **Mine grammar points** (on): sentence grammar such as んだ, でしょう, ください and みたい becomes cards.
  - **Mine interjections** (off): every interjection the dictionary lists (えっと, ねえ, あっ, ははは).
  - **Mine words after a て-form** (on): やる, いただく and くださる after て, and いい after て or ても (見ていただく, 渡ってもいい).
- **The word can go in any field of the note type (Settings -> Cards & Anki -> Field mapping).** A note type with the sentence first and the word later is accepted and mined as mapped. The first field must still hold the word or the sentence. For such a note type, Anki Miner checks duplicates on the word field itself: a word already on a card of that note type is skipped, and two words from one line both get cards.
- **A CC button on Word Curation's video turns its subtitles off.** It is meant for videos with subtitles burned into the picture. The choice is remembered for the next run.

### Changed

- **The mining engine is updated to desktop Anki Miner 3.14.0 (desktop `2a57ef4ae`).** The entries that follow are what it changes in mining and on the cards.
- **Japanese mines many more everyday words and expressions.** Examples:
  - kana words and interjections (あの, やっぱ, はい, うん, ありがとう);
  - grammar expressions as one word in every inflection (という, として, ことがある, かもしれない);
  - ある, いる, なる, できる and いい where they are the line's own word (猫がいる);
  - family words in kana (おばあちゃん);
  - kana connectives and set greetings;
  - katakana nouns a dictionary lists (スマホ);
  - doubled sound words (ドキドキ);
  - more counters with Mine numbers with their counters on (５体, ３曲).

  After a verb, an adjective or て, helper words are still skipped.
- **Japanese verb cards show the verb the line uses, and readings follow the sense.**
  - Verbs: 持て mines 持つ, 刺された 刺す, 帰れない 帰る.
  - Readings: 何 reads なん before だ and なに elsewhere; 抱く, 表, 開く and 私 read by context.
- **Card media is made faster.** Words from the same subtitle line share one screenshot and audio encode. Parallel media workers default to one per CPU core, up to 12 (it was 6); a value you set yourself is kept.
- **Installed dictionaries take three to seven times less space.** Each one is rebuilt once, automatically, at the first launch after the update, which can take a minute or more for a large dictionary.
- **Dictionary imports are faster.** Parsing is faster in the spaCy languages (German, Portuguese, Hungarian and others) and in Korean, because lines are tagged in batches.
- **The default subtitle cleanup keeps clock times and number ranges (10:30, 2〜3日).** A stored cleanup pattern equal to an earlier default now reads as the current default; an edited pattern is kept.
- **A subtitle track counts as rolling only when most of its lines overlap,** and "Skip openings, endings and signs" picks the main style by screen time.
- **EPUB, Aozora and plain-text books split and label sentences better.** This covers Project Gutenberg headers, Aozora same-line headings, Kakuyomu emphasis, ruby bars and full-width decimal points (３．５).

### Fixed

- **Chinese lines and caption labels in Japanese subtitle files are no longer mined.** This covers a fansub's Chinese credits, the Chinese style of a bilingual ASS file, sound labels (〔ドアの開く音〕), 回想 and 心の声 rows, and song styles. Pieces of a name (雁助, 欧介) are no longer mined either.
- **Card pictures from videos with non-square pixels are no longer squished.** With audio padding 0, a zero-length subtitle line no longer puts the rest of the episode on the card.
- **Importing known words handles more files (Settings -> Word filters -> Import known words).**
  - A tab-separated list whose meaning holds a comma imports the word.
  - A file exported by Anki Miner (`word,source,added_at_utc`) no longer imports its header as a word.
- **Japanese subtitles over Word Curation's video use the Japanese font.**
- **Vietnamese words such as "mua" no longer get a duplicate card on every run when decks are excluded or suspended cards are ignored.**
- **A settings backup without a mining language restores as Japanese settings.**
- **Japanese kana-only words get their own kana as the reading (ズルい, キツい), and 不味い reads まずい.**
- **Dictionary glossaries with cloze markup (`{{c1::…}}`) are unwrapped to their text on the card.**
- **Chinese and Cantonese cards made with CC-CEDICT get their Measure Word.**
- **Expanding a card's sentence to neighbouring lines keeps the corrected furigana (お父さん).** The curation preview's translation keeps every line of the translation track.

## [2.2.0] - 2026-11-09

### Added

- **"Ignore suspended cards" (Settings -> Word filters).** A word whose only AnkiDroid cards are suspended counts as unknown: it can be mined again, and the i+1 sentence rule treats it as new. A note with any unsuspended card still counts as known. Off by default. With "Use the local known-words database" on, words cached before stay known until Rebuild cached words.
- **"Mine numbers with their counters" (Settings -> Word filters, Japanese).** A number and its counter make one card fronted as the line writes it (4人, 一個, ３本), read with the counter's sound changes (よにん, いっこ, さんぼん) and defined by the counter's own dictionary entry. About 30 common counters are covered; a decimal or a fraction is left as before. Off by default.
- **Set a clip's start or end at the playhead (Word Curation).** Two buttons beside the clip slider move that end of the word's clip to where the video is, also past the slider's default range, and playback carries on. When the clip would be shorter than 0.2 seconds or longer than 30, the other end moves with it.

### Changed

- **The mining engine is updated to desktop Anki Miner 3.12.0 (desktop `1500fd7f`).** The entries that follow are what it changes in mining and on the cards.
- **Japanese mines common kana-only words and the kana spelling of words usually written in kanji.** もう, この, こと, ため, わたし, じっと, おなか and about 2,000 more become cards; before, every hiragana-only word other than a verb or adjective was dropped. A listed word must still be in an offline dictionary. To keep them off cards, pick Skip hiragana-only words (Settings -> Word filters -> Script type).
- **Japanese mines a word and its particle as one card where JMdict lists them as one word (本当に, 誰も, 一人で, 今まで).** Before, the card was 本当 or 誰 and the particle was dropped.
- **Japanese mines everyday place names (日本, 東京, パリ) and words built on them (日本人, 中国人).** Person names and places only JMnedict lists stay out.
- **Japanese cards take the everyday reading of 私, 明日, 何 and 日本語 (わたし, あした, なに, にほんご).**
- **A Japanese verb before 〜そう is mined as the verb (落ちそう -> 落ちる), and a word restarted after an ellipsis is mined (ボ……僕 -> 僕).** The bold on the sentence now covers そう, さ and がる, and the て + くれる, もらう, みる and いく chains.
- **Word Curation lists only the other sentences a word could be mined from.** With "Only i+1 sentences" on, lines holding other new words are left out, and so are lines over the sentence length limits. A whitelisted word still lists every line.
- **Romanian cards front the dictionary form, and verbs the citation infinitive (`a vorbi`).** The dictionary, frequency and known-word lookups still read `vorbi`. Lone caption letters and clitic pieces no longer become cards, and interjections and verbs no longer show a gender.
- **Word lists no longer match a Japanese word through a lemma written with other kanji.** A whitelisted 返る no longer forces 帰る onto cards, and a blacklisted 掛ける no longer drops 賭ける; kana spellings such as わかる still match.

### Fixed

- **Romaji lines under Japanese captions stay out of the card's sentence.** In a cue of two or more lines, a line with no kana or kanji is left out; a cue with no Japanese line is kept whole.
- **Clips from rolling auto-generated captions no longer run into the next line.** In a subtitle where most cues overlap the next one, each cue now ends where the next starts.
- **A known 〜する verb covers its 〜される, 〜すべき and 〜せない forms.** 愛される is no longer mined as 愛す once 愛する is known.
- **Videos whose audio tracks are named but not tagged use the mining language's track (Video tab).** A track named "Japanese", 日本語 or JPN with no language tag is used for card audio and played in Word Curation, and the audio track picker's Auto choice matches. A track tagged with another language is still never used.
- **Dictionary images keep the size their dictionary sets, and definitions use the note type's own line spacing.** Kiku's glossary-split pages keep the definition styling, and Senren no longer shows a blank line under the dictionary name. Cards mined before keep their old styling.
- **Fill in automatically leaves the furigana and pitch fields unmapped outside Japanese (Settings -> Cards & Anki -> Field mapping).** Before, Anki Miner Note's fields were mapped in every language, behind rows only Japanese shows.

## [2.1.2] - 2026-11-02

### Fixed

- **The bundled Pillow, NLTK and certifi libraries are updated to fix published security advisories.** Pillow is now 13.0.0, NLTK 3.10.4 and certifi 2026.10.23.
- **Cancelling an automatic dictionary update no longer restarts it at every launch.** A cancelled install now counts as that week's run, as a finished one does. The run fills every mining tab with its progress card, so Cancel means "not now", and JMdict publishes nearly every day, so every launch used to find an update again. Update Now (Settings → Resources → Dictionaries) still runs at any time.

## [2.1.1] - 2026-10-22

### Fixed

- **The bundled Pillow, urllib3 and AnyIO libraries are updated to fix published security advisories.** Pillow is now 12.3.0, urllib3 2.8.0 and AnyIO 4.14.2.

## [2.1.0] - 2026-10-18

### Added

- **"Pick the clearest sentence for each word" (Settings -> Sentences).** When a word appears on several lines, its card uses the line with the fewest unknown words and a comfortable length instead of the first one. Curation still lists every line.
- **"Skip openings, endings and signs" (Settings -> Sentences).** Lines whose subtitle style marks them as a song or a sign, and lines inside a video's opening, ending or preview chapters, stay out of mining and curation. Chapters count only in files with a moving picture.
- **"Even out audio volume" (Settings -> Media).** Sentence clips are brought to one loudness and fade in and out over 30 ms.
- **"Crop manga pictures to the speech bubble" (Settings -> Media).** A manga card's picture shows the word's text block and the art around it; a page with no text box keeps the full page.
- **"Count a word as known only after its card has been reviewed" (Settings -> Word filters).** The i+1 sentence rule then counts a word as known once its AnkiDroid card has been reviewed; mining still skips every word that has a card. Off by default. If AnkiDroid cannot answer the reviewed search, the run counts every card, as before.
- **`{series}`, `{episode}` and `{volume}` in card tags (Settings -> Cards & Anki).** `mined::{episode}` tags a Video or Audio card with its file name; a book's title is its `{series}` and a manga volume its `{volume}`. A filled-in tag longer than AnkiDroid allows is shortened instead of failing the run.
- **A Japanese EPUB's own furigana sets the card's reading (Reading tab).**
- **A warning that AnkiMobile cannot play Opus clips (Settings -> Media).** It shows while Opus is the audio format.

### Changed

- **New installs start with the four new switches on, 96 kbps audio, a bold mined word, cards in order of appearance and subtitle cleanup.** Cleanup is on for Japanese, and for Chinese and Cantonese the first time they are opened. An update keeps every setting as it was, also when an older settings backup is restored: the four switches stay off, audio stays at 192 kbps, and a language you already mined in keeps its cleanup setting.
- **The mining engine is updated to desktop Anki Miner 3.9.0 and later (desktop `6ca809fe`).** The entries that follow are what it changes in mining and on the cards.
- **Definition and Glossary fields hold definitions only.** Tag chips and JMdict's forms row are gone, senses are numbered only when there are two or more, and a dictionary's name appears only in a field that stacks two dictionaries. A dictionary with its own stylesheet, such as Jitendex, keeps its own entry text. Cards mined before keep their old layout.
- **Sentence audio is mono, and card pictures are at most 720 pixels high.** A shorter video is never enlarged. Opus clips are capped at 256 kbps.
- **One card per sentence moves a word to another line it appears on (Settings -> Sentences).** The word is skipped only when every one of its lines is taken.
- **The Source field leaves out release groups and resolutions.** `[SubsPlease] Frieren - 01 (1080p)` reads `Frieren - 01`.
- **Everyday Japanese words such as 魔王 are no longer skipped as names, and 思わず, 実は and similar words are mined whole.** Plain 知らせる is mined as itself, and 彼の方 joins only when the line reads it as one word.
- **EPUB copyright, contents and index pages are no longer mined (Reading tab).**
- **A run warns when its subtitles or text look like another language (run result).** The check reads the first 200 content words against the language's dictionaries; the run still goes ahead, and the check is skipped when the language has no dictionary installed. The warning is in English.

### Fixed

- **Karaoke and animated sign frames count as one subtitle line.** A styled opening that repeats a line no longer inflates word counts or makes 50 ms sentences.

## [2.0.0] - 2026-10-15

### Added

- **Korean mining.** The Kiwi tokenizer ships in the app; its 88 MB model and the recommended KRDICT Korean-English dictionary download for the language.
- **Translation subtitles (Video tab).** With Settings -> Sentences -> Secondary subtitles on, a second subtitle file and its timing offset fill the Sentence translation field mapped under Settings -> Cards & Anki.
- **"Minimum frequency rank" (Settings -> Word filters).** It skips words more common than it, and "Include words missing from the frequency list" keeps unranked words while either end is set.
- **"Treat kana spellings of known words as known" (Settings -> Word filters).** On by default, as before; it can now be turned off.
- **"Mine full sentences across subtitle lines" (Settings -> Sentences).** Joins subtitle lines that do not end a sentence, so the card gets the whole sentence. Off by default; Reading sources ignore it.
- **"Create cards in order of appearance" (Settings -> Cards & Anki).** Cards follow the order the words first appear even with "Always mine whitelisted words" on, which otherwise puts whitelisted words first.
- **Mining in Hebrew, Indonesian, Arabic, Persian and Thai (Settings -> Language).** Each language keeps its own dictionaries, filters, deck and card fields. Arabic and Persian offer "Download and switch" for their language data. After a switch the Cards & Anki tab opens on the note type to pick, and the field map lists the language's own fields, such as Hebrew's transliteration.
- **Mining in Turkish, English, Catalan, German, Portuguese, French, Spanish, Italian, Dutch, Norwegian Bokmål, Romanian, Greek, Finnish, Hungarian, Croatian, Swedish, Polish, Lithuanian, Danish, Slovenian, Russian, Ukrainian, Vietnamese, Cantonese and Chinese (Settings -> Language).** Each has recommended dictionaries and frequency lists; all but Turkish and Chinese offer "Download and switch" for their language data.
- **Hebrew, Arabic and Persian text reads right to left in curation, definitions and pasted Reading text.**
- **Recommended dictionaries and frequency lists for Hebrew, Arabic, Persian, Indonesian and Thai (Settings -> Resources).**
- **Outside Japanese, words no audio pack has are spoken by the device's offline text-to-speech voice (Settings -> Resources -> Word audio).** The card shows whether the device has a voice for the language.
- **"Mine words" in other apps' text selection menu, and plain-text sharing to Anki Miner.** The text waits in Reading -> Text until you tap Mine.
- **A notice when a run finishes or stops while Anki Miner is in the background.** Tapping it opens the run's tab.
- **Finish (N) on multi-page curation.** It mines the words picked so far and skips the remaining pages.
- **A Paste button for Reading -> Text.**
- **The words a run did not mine, and why (run result -> Details).** They are grouped by reason, such as already known or no dictionary entry, and, where a setting decides it, the setting to change. A search finds one word.
- **"Fill in automatically" recognises Lapis, Kiku, Senren and Anki Miner Note (Settings -> Cards & Anki, setup wizard).** The button, formerly "Fill mappings from field names", fills every field and the pitch category format, plus the card type marker when a card type is chosen; Lapis, Kiku and Senren only when mining Japanese. The wizard also links Anki Miner Note for anyone without a note type.
- **A Language row in the field map (Settings -> Cards & Anki).** It writes the card's language code, such as ja, and a note field named Language or Lang is picked for it automatically.
- **Dictionary updates (Settings -> Resources).** Dictionaries, frequency lists and pitch-accent sources whose publisher posts updates, such as Jitendex, JMdict and Wiktionary, are downloaded again from that publisher over HTTPS, without a hash check, and keep their order, on/off state and attribution. It is on for everyone, including after an upgrade, and runs about once a week while Anki Miner is open; automatic downloads wait for Wi-Fi or another unmetered network, Update Now does not. Turn off "Update automatically once a week" there to stop it. The app gains the network-state permission, granted at install, to tell Wi-Fi from mobile data.
- **"Exclude hangul-only words" and "Exclude words containing hanja" for Korean (Settings -> Word filters).**
- **Animated screenshot format and size (Settings -> Media).** Format picks AVIF or WebP, and Size (Small, Balanced, High) replaces the quality field; Clip length's lowest step is "Same as sentence audio".

### Changed

- **Settings follow desktop's layout.** "Anki" is now "Cards & Anki", and its excluded decks moved to "Word filters", formerly "Filtering". A new Sentences tab holds the subtitle text cleanup, moved from Media, and the sentence length caps and target bolding, moved from Filtering; deduplication and the i+1 filter are one "Sentence rule" choice there. Subtitle cleanup is one "Remove speaker names, sound effects and music notes" box, with the pattern and its presets, now including Dialogue dash, under "Edit the pattern (advanced)". Media splits into Sentence audio, which gains Text-to-speech from Word audio, and Screenshot. Word filters has one "Script type" choice and one box for skipping names of people, places and companies. "Colour the reading by tone" and "Pitch category format" sit in the Cards & Anki field map beside the rows they format, and the marker field is under "Customise marker field names". The Resources audio panel is now "Word audio".
- **The mining engine is updated to desktop Anki Miner 3.8.0.** The entries that follow are what it changes in mining and on the cards.
- **Whitelisted words are mined even where the part-of-speech or script rules skip them, such as names, interjections and hiragana-only words.** A word outside the mining language's script still is not.
- **Whitelist and blacklist entries match half-width and variant spellings, so ｺｰﾋｰ on a list matches コーヒー.** Other languages match their own variant forms the same way.
- **The i+1 filter judges a sentence by each word's card front, not its dictionary lemma.** A line holding only 取る is no longer taken as 撮る's sentence.
- **Occurrence counts follow the card front, so 賭ける no longer counts 掛ける's lines (Reading tab).**
- **With i+1 on, the default sentence offered when curation opens no longer merges in a line holding a second unknown word.** A sentence you pick still merges.
- **The sentence length caps and the One card per sentence rule are checked again on a merged sentence (Settings -> Sentences).** With "Mine full sentences across subtitle lines" on, a short fragment could become a card far over the cap.
- **Words that differ only in capitals, such as German Essen and essen, give one card per run.**
- **Subtitle cleanup removes a sound caption wrapped over two lines whole, turns an ASS hard space into a space and collapses runs of no-break spaces.** Sentences outside Japanese keep French-style no-break spaces.
- **In Arabic, Greek, Persian, Hebrew, Russian, Thai, Ukrainian and Cantonese, the English line of a bilingual subtitle no longer ends up in the sentence.**
- **SAMI and WebVTT files whose first characters do not show the format are read by their extension instead of failing.**
- **Inflected Japanese verbs take their reading and furigana from the line, so 言っ is carded as 言う with いう.**
- **The Pitch position field gets a numeric downstep, such as 2, from pitch dictionaries that give H and L patterns.**
- **Words after a Korean contracted verb are now mined.**
- **An all-Hanja Korean word is carded under its hangul headword, such as 학교 for 學校, with the Hanja in its own field.** It counts as known under that hangul form.
- **German plural-only nouns are labelled die (Pl.).**
- **Indonesian cards keep each affix on one line in the Affixes field.**
- **Long Hebrew runs no longer leave the odd word without its dictionary form.**
- **A Turkish word that starts with an apostrophe no longer fails the run.**
- **A note type's styling can override Chinese and Cantonese tone colours and the definitions' muted and accent colours.** Wiktionary tags in definitions show as chips, and JMdict definitions on Lapis cards get their separators right.
- **.mokuro volumes in languages other than Japanese mine their text (Reading tab).** They used to give only the Japanese sound effects.
- **A headerless ruby novel in .txt keeps its opening paragraphs (Reading tab).** A mostly UTF-8 Japanese .txt with one bad byte no longer turns into garbled text.
- **In Arabic, Persian, Hebrew and Thai, a stray ASCII quote no longer joins two sentences into one (Reading tab).**
- **Chinese and Cantonese words with two readings, such as 行, get the audio-pack recording for their reading (Settings -> Resources -> Word audio).** Re-importing an audio pack replaces its cached audio.
- **Dictionary import accepts a Yomitan index that gives its format as version (Settings -> Resources).** A frequency list import keeps a word's largest count when its rows repeat.
- **A note field named POS is now picked for the PartOfSpeech row, as on desktop (Settings -> Cards & Anki).**
- **"Maximum sentence characters" and "Pitch category format" are kept per mining language (Settings -> Sentences, Settings -> Cards & Anki).** Languages you had already used keep the value you had before the update; a language you open for the first time starts from its default.
- **Mining languages are listed by their own names, such as 日本語 and עברית, Latin script first (Settings -> Language, setup wizard).** Searching settings for the English name still finds the list.
- **Cards from the Video and Audio tabs are added in the same order on every run, following the subtitles.** They used to follow whichever clip finished extracting first, so the order changed from run to run.
- **The dictionary-name line in definitions takes the note type's styling (Senren, Lapis) on new cards.** Anki Miner's grey label used to override it.
- **Known-words import reads UTF-16 files, such as Excel's Unicode Text export (Settings -> Word filters).** They used to be refused as unreadable.
- **Known-words import also reads EUC-JP files (Settings -> Word filters).** A Japanese list that neither UTF-8 nor Shift-JIS decodes is now read as EUC-JP, as desktop does; a file that imported before reads exactly as it did.
- **The notice that a frequency cutoff was ignored is translated and names Settings -> Resources.** It appears when a cutoff is set but no ranked frequency source is loaded.
- **Some result-screen notices are reworded.** "already in Anki" now reads "already known", and a subtitle or document with no Japanese text says so instead of "No words found". The notices for a run where no word's media could be extracted and for an image archive that cannot be opened are reworded too. These engine notices stay in English.
- **Audio-track auto-pick also recognises regional tags such as `jpn-JP`.** Before, only `ja` took a regional suffix.
- **CI runs the Android checks as three parallel lanes.** One job did everything and took 19m48s, of which a single step — `Run JVM tests, lint, and assemble audited APKs` — was 13m52s. Inside it, lint was 340s (`lintAnalyzeEmulatorDebug` alone 141s) and the arm64 release 238s (`minifyDeviceReleaseWithR8` 132s): 578s of 832s spent on two things instrumentation does not need, since `run-api26-instrumentation.sh` wants only the two `emulatorDebug` APKs. `Android instrumentation (API 26)`, `Android lint` and `Android device release` now run concurrently, each assembling what it audits, so no artifact is passed between them and every `check-native-artifact.sh` and `check_runtime_artifact.py` invocation the single job ran still runs. `Android API 26` survives as a `needs`-gated aggregator carrying the name the branch ruleset requires, so the required-check set is unchanged and no repository setting moved; it is `if: always()`, because a job skipped by a failed dependency never reports a conclusion and would hang the pull request instead of failing it. The five setup steps became the composite action `.github/actions/android-build-toolchain`, so three lanes share one locked `sdkmanager --install` rather than three copies that drift — `test_ci_sdk_packages.py` parses the first install block it finds and would otherwise have policed one lane of three. That action also fabricates `$ANKI_MINER_ANDROID_TOOLCHAIN_ROOT` once and exports it, replacing the symlink preamble each audit step used to repeat, and `.github/dependabot.yml` gains the nested directory, which the `/` entry does not scan.
- **Gradle is no longer pinned to one worker and a 2 GiB heap.** `--no-parallel --max-workers=1 -Dorg.gradle.jvmargs=-Xmx2g` was passed by both CI and `ANKI_MINER_GRADLE_ARGS`, and lint analysis and R8 are precisely the two tasks that scale with workers and heap. The rationale was whole-system OOM kills, retired when swap went 8 GiB -> 40 GiB on 2026-07-30; the two commits that introduced the pinning recorded no reason, and no decision record covers it. The flags come off both lanes, `org.gradle.parallel` and `org.gradle.workers.max` are deleted rather than raised so the worker count tracks whatever host runs the build, and the heap moves to `org.gradle.jvmargs` in `gradle.properties` — until now dead config, because the command line overrode every line of that file except `org.gradle.caching`. `--dependency-verification strict` is untouched and remains the reason the shared argument array exists; `test_android_test_resources.py` now pins that, `--no-daemon` and the task position, and fails if the worker pinning returns.
- **Curation opens on the full sentence when "Mine full sentences across subtitle lines" is on.** "+ Previous line" and "+ Next line" extend that sentence, and "Reset lines" returns to the single line.
- **Curation shows each sentence's translation when a translation subtitle is picked.**
- **Curation definitions open on the sense that matches the word's part of speech, as on desktop.**
- **Importing a dictionary whose own data names another language says so (Settings -> Resources).** It is still imported.
- **Japanese words, sentences and definitions in curation and Reading use Japanese character shapes.** On a phone set to another language some kanji used to show their Chinese forms.
- **The APK is about twice the size, roughly 110 MB.** The new languages' tokenizers ship in the app; their models and dictionaries still download only for the language you pick.
- **The setup wizard has desktop's four pages: Language, Downloads, AnkiDroid and Ready.** One tap on Downloads fetches UniDic and the dictionaries, the AnkiDroid page connects and picks the deck and note type, and Back is the arrow at the top.
- **Video, Audio and Reading keep their inputs on one screen.** Mine, or the progress bar and Cancel, sits in a bar at the bottom; the result line and Undo appear under the inputs, and Mine starts the next run.
- **The subtitle timing offset and Test timing appear once a subtitle is picked, and Audio tracks once a video is (Video and Audio tabs).** Test timing sits beside the offset field instead of as a full-width button further down; with nothing picked, one line says which files to choose.
- **Results lead with how many notes were added to which deck, then Undo.** The rest is under Details.
- **Curation has one header row with a select-all checkbox and the run's total.** Candidates sit as flush rows, and the open row shows the sentence and definition first, with the frame or page inline.
- **Fresh installs follow the system light or dark mode (Settings -> UI).** A theme you already chose stays.
- **The theme picker lists the app's own themes first and the rest under Other (Settings -> UI).**
- **Settings show import tools, reorder arrows and Remove only when they can act, and search hides the tabs.**
- **The mining tabs' setup notice counts what is left and installs a dictionary in place.** Continue setup reopens the wizard on the first unfinished page.
- **Notification permission is asked when a download or run first needs it, not at launch.**
- **The progress notification shows the step and the same whole-run bar as the app.**
- **One quiet Map fields line on the mining tabs when sentence audio has no card field.**
- **File pickers open in the folder of the file picked beside them.**
- **A stock two-field note type gets Definition on its Back field when first picked (Settings -> Cards & Anki).**

### Removed

- **The "Limit sentence length" switch.** The two caps under Settings -> Sentences apply on their own, and 0 means no limit. Caps the switch kept off are reset to 0 on upgrade and when an older settings backup is imported, so what gets mined does not change.
- **The Jisho online definition lookup, as on desktop 3.8.0.** Definitions come only from installed dictionaries, so no word you look up leaves the device. A saved Jisho setting is dropped on upgrade, and backups that carry it still import.
- **The "Local import complete" card (Settings -> Word filters).** It kept showing the counts from the last frequency, pitch, audio-pack or known-words import; each resource's own row already shows them.

### Fixed

- **The Discord logo in the settings header draws as the Discord logo.** The mark shipped in 1.1.0 is Simple Icons geometry pasted in verbatim, and icon sets ship SVGO-optimised paths, which write an arc's two boolean flags as a single glued token — `0 00-4.8851` rather than `0 0 0 -4.8851`. Compose's path parser honours that form only on the first segment of an `a`/`A` command; an implicitly repeated segment falls back to generic float scanning, so the two flags merge into one value, every parameter after them shifts by one, and a trailing segment left short of seven values is discarded. `ic_discord.xml` parsed to 41 nodes and 14 arcs instead of 44 and 17 — three of the small joining arcs vanished, and the two large head-outline arcs (radius 19.7363 and 12.2986) drew with the wrong sweep flag and the wrong endpoints. Nothing failed loudly: the drawable loaded, it was simply the wrong shape, and only a render catches that. The flags are now written separated and nothing else about the path moves, so the file is still the Simple Icons mark. The platform vector parser is never involved here — the icon is only ever loaded through Compose. A new unit test parses every drawable's `android:pathData` twice, once as written and once with its arc flags separated, and fails when the two disagree, which is exactly the state an icon pasted out of an optimised source arrives in.
- **Curation previews UTF-16 and EUC-JP subtitles again (Video and Audio tabs).** Since 1.0.0 any subtitle that was neither UTF-8 nor Shift-JIS showed "Subtitles unavailable for preview" and gave the line-widening controls no cue list: the encoding detector was handed a file path where the engine now takes bytes.
- **A run stopped by a resource that needs re-importing says so in your language and names Settings -> Resources.** It used to show English text pointing at desktop menus.
- **The update check's status no longer goes stale (Settings -> Diagnostics).** A rare race could show the check running after it finished, keeping Check now disabled, or idle while it ran.
- **A word whose only card is in an excluded deck gets a new card (Settings -> Word filters).** It used to reach curation and then be skipped as already in Anki. As on desktop, a word is now skipped only when a deck outside the exclusions knows it.
- **Known words come from the word field of note types that do not start with it, such as Migaku and Core 2k/6k.** Migaku puts the sentence first and Core 2k/6k an index. Each note type's first 200 notes decide which field holds the word, as on desktop. The scan used to read every note type's first field, so Migaku sentences counted as known and its target words never did.
- **After a permanent AnkiDroid permission denial, setup offers Allow in Android settings.** It used to keep asking through a dialog Android no longer shows.
- **AnkiDroid setup says what to do in one plain sentence instead of the raw provider error.**
- **A setup failure's snackbar shows once, and not on a screen that already shows the failure.**
- **Undo survives Android closing Anki Miner in the background.**
- **A run Android stopped in the background says so instead of reporting a crash.**
- **Tapping the import notification opens the app.**
- **Accent text and disabled buttons stay readable on every theme.**
- **At large text, field labels stay on one line and the bottom navigation shows icons only.**
- **Curation says "1 occurrence", caps the frame's height, hands the swipe back to the list at the definition's edge, and styles definitions as the card does.**
- **The timing preview stays clear of the system bars (Video tab).**
- **The Audio tab calls its subtitle file Subtitles, and a wrong subtitle file type names the accepted formats.**
- **The community links in the Settings header stay on one line.**
- **Runs on Android 14 no longer fail right after curation, and cancelling just after confirming curation no longer crashes the app.**
- **Long books reach curation without failing or stalling, and Cancel responds while they load.** A word on very many lines lists only its earliest sentences.
- **A note too large for AnkiDroid is skipped instead of failing every card in the run, and very large selections no longer fail.**
- **A deck name or tag that differs from AnkiDroid's only in capitals, or in spacing around `::`, no longer fails every run.**
- **Stopping a run during card creation reports it as cancelled, not failed, and marks the words of the cards already added as known.**
- **Damaged saved settings no longer crash the app at launch.**
- **Several runs in a row no longer fail or crash the app on older Android versions.**
- **A settings file saved or loaded while resources are still loading keeps your dictionary choices (Settings -> Diagnostics).**
- **Decks named with emoji sequences can be picked, and decks the app cannot use are hidden with a note instead of failing to save.**
- **A card interrupted on its way to the target deck gets there once AnkiDroid is reachable again.**
- **An Undo interrupted while deleting notes stays offered until it has also taken the run's words back out of known words.**
- **A first field holding an invisible formatting mark, such as a zero-width space, no longer fails the run at card creation.**
- **A file or series name with one of the newest emoji no longer fails every run on Android 16.**
- **Manga and EPUB cards no longer lose their pictures when Android clears the app's cache during a run (Reading tab).**
- **Picking a file no longer fails while another file copies, or crashes the app when the file cannot be read.**
- **An import no longer hangs when a cloud or USB source stalls.**
- **Import buttons keep working after Android closes the app while it checks a custom dictionary (Settings -> Resources).**
- **Manage known words reloads its list after Remove selected or Reset, and Load more no longer crashes the app (Settings -> Word filters).**
- **Star, Discord, View release and the attribution links no longer crash the app on a device with no browser.**
- **Retry after a failed settings save or word-list removal repeats it instead of opening a file picker.**
- **Test timing and the curation preview play the audio track the cards are made from.**
- **The curation definition pane shows each word's own entry when two words share a reading, such as 言う and 結う.**
- **Rotating the phone or switching tabs no longer scrolls curation, or a finished run's result, back to the top.**
- **In landscape, Test timing keeps Apply, Cancel and the cue list on screen (Video tab).**
- **The file rows wait while Audio tracks loads instead of silently dropping a file picked meanwhile (Video tab).**
- **Loading Audio tracks or the Test timing preview no longer shows the notice that a run is active (Video and Audio tabs).** The tab's own loading counted as another run; Audio tracks shows a spinner and Test timing is disabled while they load.
- **The Audio tab accepts audio files whose names lack an extension, such as those from the picker's Audio section.**
- **A link in an imported dictionary can no longer open an outside website from a card.**
- **The diagnostics bundle no longer names the dictionary images on your cards (Settings -> Diagnostics).**
- **Third-party notices show licence texts as written, section numbers included.**
- **A Reading run that runs out of memory while the device voice speaks sentences stops instead of making cards without audio.**
- **Undo after switching the mining language takes the run's words out of the known words of the language the run mined.** It used to use the language now selected.
- **Hebrew, Arabic and Persian words read right to left in Manage known words (Settings -> Word filters).**

## [1.1.0] - 2026-09-08

### Added

- **Star and Join Discord buttons (Settings header).** The desktop app has carried the pair in its menu bar since it shipped and Android had no route to either — the repository URL existed only as a private constant behind Settings → About, and there was no community link anywhere. The four tabs carry no top app bar and there is no overflow menu, so the settings header is the app's only always-reachable outbound surface; the pair renders there through `AdaptivePairedActions` as two secondary actions, peers of each other and of nothing else, and last within the header so a setup failure or an active operation keeps the top of the page. `AppLinks` now holds the repository, privacy-policy and Discord invite in one object, because the privacy-policy URL is built from the repository URL and a divergence between the two is invisible until a user taps; `AttributionScreen` drops its own two constants onto it. The Discord mark is drawn with `tint = Color.Unspecified` so the brand blurple survives both themes — tinting it to the button's content colour would turn a recognised mark into a generic glyph — and its `contentDescription` is null because the adjacent label already names the destination. Both strings ship in all twelve catalogues, and the invite is the same one the desktop app and both READMEs carry.

### Changed

- **Settings -> Resources replaces the Dictionaries, Audio and Frequency tabs.** Four of the eight tabs held the same thing — a priority list of installed resources with an importer — and Audio and Frequency each spent a whole tab stop on a single card. The four panels now share one tab in the slot Dictionaries held, each behind a disclosure carrying its enabled/total counts and closed on arrival, so the tab is shorter closed than any one of the tabs it replaces was open. Both jump paths open the panel they scroll to — a failure deep link and a settings-search hit — and a panel whose own origin is reporting a failure opens itself, because the failure is printed inside it. `CollapsibleSettingGroup` grew optional hoisted state for that: the deck-list callers keep the group's own state, the resource panels hand it to a `SettingsPanelExpansion` holder saved as the set of open keys. The deep-link index table is re-pinned rather than replaced by a recorder lookup — the tab's one conditional card, the dictionary lookup, still trails every target above it, and a collapsed panel emits its own lazy item exactly as an open one does, so nothing shifts. Search entry ids move to the `resources.` prefix `SettingsSearchIndexTest` requires, `audio_pack_unusable_warning` names the tab that now exists in all twelve catalogues, and `b3_settings_category_dictionaries` is replaced by `b3_settings_category_resources`; the audio and frequency category keys stay, because oversized-archive messages use them as nouns.
- **The mining screens no longer show a heading that repeats what is under it.** The phase heading was the last of the two titles that survived hiding the top app bar on tab destinations, and on four of the six phases it said nothing the screen did not already say: "Video Mining" under a highlighted Video tab, "Preparing mining run" and "Mining in progress" directly above the live stage line that names the actual step, and "Word Curation" beside the selection count. All four are gone and the space goes to the content beneath them; the terminal heading stays, because a cancelled run that created no cards has nothing else on screen that reports what happened. The heading was also the TalkBack anchor that each phase change focused, so that machinery — a per-phase `FocusRequester`, a `focusable()` heading and the `mining_phase_heading` tag — is retired in favour of the `paneTitle` semantics both screens already set on the phase root, which is what announces a pane change to begin with. No string was dropped: every phase title is still read out through `paneTitle`.
- **The dictionary Replace action moved from the row to the panel toolbar (Settings -> Resources).** Every occupied dictionary row carried a `Replace...` text button — the only one of the four resource panels that did — and the row's title column is its single flexible child, sharing the width with a 48dp checkbox and two 48dp arrow slots. On the 320dp screen the CI emulator uses that left the dictionary name 3.4dp: an ellipsis and nothing else. The action could not simply be deleted. Pitch, frequency and audio packs need no row button because their importers resolve an existing install by derived id or display name and overwrite it, but `customDictionaryTarget` allocates the next free `-2`/`-3` suffix instead, so a dictionary re-import always duplicates and the row action is the only in-place path; it is also the one import flow allowed to run while `startupReadiness` is `FAILED`, which is how a schema-stale custom dictionary that blocks the app at startup gets repaired (issue #13), and three shipped failure strings steer the user at it. It now renders in the panel toolbar next to Add, scoped to the selected row exactly as the toolbar's remove button already is — Repair for a broken catalog slot, `Replace...` for every other occupied one, absent when the selection offers neither. It also drops from the text-button "exit" wrapper, documented for back, skip, cancel and dismiss, to the outlined secondary its toolbar peers use, leaving Add as the panel's one filled accent. Row assembly and its Repair-vs-Replace rule are untouched, so no string, ViewModel, service, bridge or Python code changed; the test tag stops being row-scoped because a panel now shows at most one of these. A new instrumented case pins the title at 100dp on a 320dp surface and fails at 3.4dp with a button put back on the row.

### Fixed

- **The download is named `anki-miner-android-<version>-arm64-v8a.apk`, the name the README gives.** v0.10.2 and v1.0.0 shipped their asset as `app-device-release.apk` while `README.md` told users to download `anki-miner-android-<version>-arm64-v8a.apk`. Nothing ever produced that name: it lived in prose in `README.md` and `scripts/README.md` and was applied by hand at upload time, and `gh release create path#label` sets an asset's display label rather than its name, so the rename has to happen on disk. `assembleDeviceRelease` now names the output `anki-miner-android-$appVersionName-arm64-v8a.apk` whenever a release keystore is configured, so the correct name is already at the path the release procedure uploads from, and the version in the filename also catches a stale APK left in the output directory by the previous release. Scoped to the signed device variant: CI has no keystore and keeps `app-device-release-unsigned.apk`, which the workflow, the S1b tokenizer script and the host test pin by name. `versionName` and the asset name now come from one `appVersionName` value, and a new case in `test_release_build_integrity.py` fails if the wiring, that single source, or the documented filename drifts.

## [1.0.0] - 2026-08-31

### Added

- **Undo a run (result card).** Deletes the notes the run created in AnkiDroid and forgets the words it marked known, from the result card on all three mining tabs — desktop has offered this from its results dialog since its own undo shipped, and Android had no delete path at all: the provider gateway was create-only, with a contract test pinning `resolver.delete` absent. The button confirms first, covers cancelled and failed runs that created notes (the engine already preserves partial note IDs for exactly this), and reports the count the provider acknowledged. Undo is host-side only, mirroring desktop's layering — the engine supplies `card_ids` and the `mined_forms` receipt it has carried since the pinned revision, and a process-owned manager deletes per note ID through a new sealed `DeleteNote` mutation, then reverts only the known-words rows that run inserted (`source='mined'`; a lemma the user added themselves is never touched, since mined inserts never downgrade a user row). The delete phase holds the Anki-setup lease so a new run's duplicate scan cannot race a half-deleted collection, and releases it before the known-words phase, which takes the resource lease on its own. Two behaviours were pinned on a real AnkiDroid 2.24.0 rather than assumed: the provider does implement note deletion although `FlashCardsContract` documents only `query()` for notes, and it reports request-count rather than affected-rows — deleting an already-gone note still returns 1 — so the receipt's deleted count carries the same "requested, not verified" semantics desktop ships. An instrumented probe keeps both observations from silently rotting under a future AnkiDroid pin bump.
- **Per-run audio track picker (Video and Audio tabs, below Test timing).** A dual-audio file — a video with a Japanese and a dub track, or a container carrying commentary — mined on whichever stream ffmpeg picked as the container default, with no way to choose otherwise. The new Tracks button probes the file (`media.audiotracks`, a bridge op backed by the vendored ffprobe enumerator already shipped for extraction) and opens a dialog listing every audio stream by language, codec and channel layout; Auto-detect preselects the first Japanese-tagged track (falling back to the first track when none is tagged) and shows which one it currently resolves to. A chosen track rides `audioTrackOverride` through the run to the engine and resets to Auto whenever the source file is replaced.
- **Curation preview plays the picked track.** The preview player maps the chosen stream's ffprobe audio index to Media3's own track-group ordinal rather than assuming group 0, verified against a real dual-audio container fixture; Auto still lets Media3 pick.
- **Curation can widen a sentence with its neighbouring subtitle lines (Video and Audio tabs).** The expanded word row grows three controls — "+ Previous line", "+ Next line", "Reset lines" — that merge adjacent cues into the mined sentence and its audio clip window, preview the merged text and timing from the run's own cue list, and snap the preview player to the widened window's start. The intent rides the curation selection as `linesBefore`/`linesAfter` (1..100, omitted when zero); the bridge stamps it onto a `dataclasses.replace` copy of the live engine word, and the engine's `_materialize_line_expansions` — cherry-picked with `expand_word_lines` from desktop issue #120 onto the pin as tag `android-pin-v2.11.0-line-expansion` (23b361ea + d43a5daf + 19f2a4c1; golden drift provenance-only) — rebuilds sentence text, surface offsets, furigana and timing between curation and phase 3, so extraction and card creation never know expansion existed. Gating is advisory and computed locally, exactly as the desktop dialog does: buttons disable at file edges and at the desktop 30 s clip ceiling (merged window + 2× audio padding), while the engine materializes whatever counts were confirmed. Picking a different example sentence resets the expansion, re-picking the same one keeps it, and counts survive process death inside the curation session state. The reading lane never shows the controls, and the bridge rejects expansion counts on a reading run (`line_expansion_unsupported`) instead of minting silently unexpanded cards.
- **The curation list pins the sentence that will be mined and folds large alternative sets (Video and Reading tabs).** An expanded word rendered every candidate sentence as its own radio row, so a high-occurrence word buried the next candidate under a screen of rows — the vendored engine caps the picker at 12 alternatives today, but the cap is already gone on desktop (`e77d4e3b` offers every compatible line), so the next engine re-pin makes the lists unbounded. Above three alternatives the list now renders the chosen sentence first — the draft's selection, falling back to the engine default — then a "Show N alternatives" disclosure; opened, the alternatives keep subtitle order as separately keyed lazy items so the long-list virtualization contract holds, and tapping one promotes it into the pinned slot while the previous choice re-enters the list at its source position. Disclosure state is scoped to the request and the focused candidate, so it resets per word and per run; at three alternatives or fewer nothing changes. The toggle's count is the pickable-sentence count, never the metadata line's occurrence count, which can run to hundreds while the picker offers at most the engine's cap. Implements IMP-008 from the 2026-08-10 audit (rank 4); the desktop curator has no counterpart — its geometry (a separate scrolling picker pane beside the table) does not transfer to a phone.
- **Manga page context in curation (Reading tab).** Curating a word mined from a `.mokuro` + `.cbz`/`.zip` pair showed only the isolated sentence text, with no way to confirm speaker, panel or visual context before creating a card from an ambiguous occurrence — the vendored engine already carried the source page's image reference and OCR block box, but the wire payload dropped both. Curation sentences from a manga run now carry `imageEntry`/`blockBox`/`locationLabel`, and a pinned page pane renders the source page with the block highlighted and a `p.N` caption, retargeting as the candidate or sentence alternative changes; the pane's collapse state persists across that retargeting. Text and EPUB runs, which have no page image, show no pane. Closes IMP-032.
- **Per-word audio clip trim (Video and Audio tabs, curation).** An expanded word's clip row now carries two drag handles over the mined sentence's audio window, a play button that previews exactly the trimmed range, and a reset; the readout seeds from `(sentence start - audio padding) .. (sentence end + audio padding)` and re-seeds whenever the sentence, its line expansion, or the padding setting changes. The trim rides the curation selection as new `clipStart`/`clipEnd` wire fields; the bridge stamps them onto a `dataclasses.replace` copy of the engine word as `clip_override`, which `resolve_audio_window` — its only consumer — honours with no added padding, so the card's audio is exactly the window the user drew. The reading lane has no timeline to trim, so the bridge rejects a clip there with `clip_override_unsupported` rather than minting a silently-untrimmed card. Playback of the trimmed window rides an ExoPlayer `PlayerMessage` timed to the out point instead of the composable's position tick, so it stops on the playback clock whether the preview pane is expanded or collapsed, and any scene-transport tap cancels a still-pending stop.

### Changed

- **The vendored Japanese mining engine is re-pinned to current desktop (`2710117d` -> `ec5e1006`).** The old pin was a cherry-pick branch tip carrying three commits — the line-expansion work and the Yomitan bank-progress callback — that have since landed on desktop `main`, so the new pin is desktop HEAD and loses nothing; 116 mainline commits come with it. Mining output is unchanged where the contract covers it: all three golden fixtures (`engine-v2`, `reading-v1`, `s4-engine-smoke-v1`) re-derive with every semantic section byte-identical and only provenance moved, and `run_head_goldens_v2.py` reports `desktop HEAD semantic drift: none`. What does change for a user: the curation sentence picker is no longer capped at 12 alternatives (the "Show N alternatives" disclosure shipped for this and now sees the unbounded list a word usable on 34 lines actually has); masu-stem nominalizations and honorific-prefix compounds are mined as nouns rather than dropped; a word no source ranks leaves the frequency sort field empty instead of stamping a 9999999 placeholder; kana-front definitions are scoped to the token's lemma (Rule A′); and Yomitan dictionary import reports determinate, monotonic insert progress with a true entry count at the end. Five overlay shadows were rebased over upstream movement and re-reviewed — `models/reading.py`, `services/__init__.py`, `services/media_extractor.py`, `services/tagger.py`, `utils/audio_track_detector.py`; the two upstream additions in that set (the ffmpeg 9 filter-file probe, the container-duration probe) belong to the condenser and the retimer, neither of which is in the Android closure, and the desktop `stdin=DEVNULL` hardening the same commits added was already in both overlays. `anki_miner.services` no longer imports `requests` at package scope, which upstream made lazy.
- **Settings -> Diagnostics bundle replaces Tester diagnostics.** The section carried the only pre-1.0 word left in the product, and it named its audience rather than its contents — the card holds the version, the source commit, a privacy line and the share button, and its sibling keys were already `settings_diagnostics_bundle_privacy` and `settings_share_diagnostics_bundle`, with the bundle's own README calling itself a diagnostics bundle. Renamed in all twelve catalogues; the shared report header drops the same word. Settings search titled this card "Share", which told the user nothing, and now uses the section title. The internal card key stays `tester-diagnostics` — it is not user-visible and renaming it would touch three files to no effect.
- **An untranslated key fails the localization gate.** A key missing from a locale catalogue was an advisory on the reasoning that Android resolves it from `values/`, so the app still renders — which is exactly why it went unnoticed until eleven keys covering a whole onboarding card had shipped as silent English in all eleven locales. A shipped locale that quietly falls back is a defect, so `audit_android_localizations.py` now files it under failures and the advisory machinery goes with it. `app/lint.xml` keeps `MissingTranslation` informational on purpose: Android lint reasons about language rather than region, and this repo ships region-only variants (`values-pt-rBR` with no `values-pt`, `values-zh-rCN`/`values-zh-rTW` with no `values-zh`), so a second differently-modelled gate would add a failure surface without adding coverage.
- **Audio packs join the schema-staleness gate.** A pack left unusable by an index schema bump made cards fall through to the online sources, or carry no audio at all, with nothing said; the re-pinned engine gates on it like dictionaries, frequency and pitch, but only when the processor is handed the scanned registry. The bridge now carries the handle the expression-audio chain already scanned through to the processor — the built chain has dropped every stale pack by then, so a chain-only handoff would have left the new family permanently ungated. `None` when the expression_audio field is unmapped or no pack is enabled, which is exactly when nothing should gate.
- **A sentence with no alternatives no longer renders a radio button (Video and Reading tabs, curation).** The desktop original hides the sentence pane entirely when a word has only one occurrence; Android kept rendering a `RadioButton` that was always selected and did nothing. The row now drops the radio, its click role, and the "tap to select" description when there is nothing to pick between, keeping the sentence text and layout unchanged.
- **Known-words import says which file it rejected, and why.** Every parser failure reached the user as one message — the same text whether the file used a text encoding the importer cannot decode, was not a known-words export at all, or was a recognised export with nothing marked known. The parser has always classified the three cases on `KnownWordsImportError.reason`, and the bridge threw that classification away at the boundary; it now maps the reason onto `known_words_unreadable`, `known_words_unrecognized` and `known_words_none_known`, with the unrecognised case listing the four supported shapes exactly as desktop's dialog does. `limit_exceeded` deliberately keeps the generic `known_words_import_failed`: an oversized file is a retryable size problem, not a "pick a different file" format problem, and it stays in `RETRYABLE_FAILURES` for that reason while the three new codes stay out of it — re-parsing the same rejected file cannot succeed, so the banner offers the picker rather than a retry.
- **The detected format is named in the user's language.** The import confirmation interpolated the engine's raw wire key, so a Migaku add-on backup announced itself as `migaku_legacy`, untranslated in all twelve catalogs. A `KnownWordsImportFormat` enum now pairs each key with a translated label, and `tools/engine-sync/tests/test_known_words_format_labels_mirror.py` parses `FORMAT_KEYS` out of the engine with `ast` and fails the secretless host job if an `engine.lock` bump adds a format the mapping does not cover. The engine's own comment has asked for that lockstep since the parser was written; until now only desktop honoured it.
- **A plain word list warns before it imports.** `isGeneric` crossed the wire and was decoded into `KnownWordsImportPreview`, then read by nothing, so a 4,000-line word list and a jpdb export with 900 known cards rendered an identical confirmation. The generic case now states that every entry will be imported, in the error colour, because the merge is additive into `source='user'` and there is no undo for it.
- **Known words are removed in batches (Settings -> Filtering -> Manage known words).** The list removed one row per tap against a bridge that has accepted 256 words per call since it shipped — `_MAX_KNOWN_WORD_MUTATION` on the Python side, an inline `require` in the codec. Rows now carry a checkbox and one "Remove selected" action sends the batch; the literal moved into `MAX_KNOWN_WORDS_MUTATION` so the codec bound and the selection cap cannot drift apart, and `SetupViewModel` drops an empty or over-sized batch rather than letting the codec's `require` take the process down. The selection survives process death through a `rememberSaveable` saver and is intersected with the current page on every reload, so a word removed, searched away or reset cannot linger in it.

### Removed

- **The Anki recovery review list (Settings -> Anki).** A run interrupted mid-mining — process death, mostly — left journaled Anki write operations that startup recovery classified into per-operation review items: one card per stored media file, engineer-language summaries ("exact postchecks failed", "Review-card deck placement needs review"), a manual acknowledgement button on each, and mining disabled until every one was clicked through. A tester hit eleven at once from a single killed run. The items asked the user to attest to journal states the app could neither verify nor repair — the acknowledgement buttons flipped a journal flag and touched nothing in AnkiDroid — so the journal now resolves its own rows at the same finalization boundaries that used to raise them: media claims take the identical typed acknowledgement transition with a system actor recorded in the evidence, uncertain note/deck commits and failed postchecks resolve directly (the engine's first-field duplicate scan makes both commit outcomes safe on the next run), and a claim still referenced by a live note materialization stays open so a resumed note can attach it. Acknowledged claims also release their media namespace reservations, fixing a second fault: an unresolved orphan claim held its namespace across restarts, so re-mining a word whose audio had been stored by an interrupted run died with a journal invariant violation. Mining no longer gates on open review items — only genuine recovery-gate blockage (a persistent staging quarantine) still blocks, with its existing admission message. The remediation rows, their evidence and the terminal audit tables are unchanged and still reach tester diagnostics; existing open items resolve on first launch after the update.
- **The three S1a spike `BuildConfig` flags, and the ARM64 acceptance line they fed.** `S1A_SPIKE_ENABLED` and `S1A_PUBLICATION_VERIFIED` were compile-time constant `true`, so the assertions and the Fake-repository branches they guarded were unreachable in every build; `S1A_ARM64_ACCEPTED` was committed `false` and read only by tester diagnostics, which meant `runtime.device_accepted=false` in every bundle and manifest, real arm64-v8a hardware included, while nothing enforced it — the release-gate task that once did was removed long ago. `FakeReadingMiningRepository` had no other caller and goes with the branch; `FakeMiningRepository` and `FakeMiningRunUndoManager` stay, both constructed directly by tests. With the flag gone the three debug factories became byte-identical to their `app/src/release/` twins and `MiningRepositoryFactoryParityTest` asserted that two identical files were identical, so both source sets fold into `main` — which also removes a dead `BuildConfig` import the release copy of `ReadingRepositoryFactory` had carried unseen, lint having only ever run on the debug variant. Losing its sole `assumeTrue` drops the S1a fixture test out of the instrumentation assumption-gated tuple, re-pinned here; the pinned executed count is unchanged at 335, and the test stays on the UNEXECUTED allowlist because a hosted runner has no `/data/local/tmp` UniDic archive.
- **The AnkiconnectAndroid capability probe (`tools/ankiconnect-fallback/`, `third_party/ankiconnect-fallback/`).** The M0 S2 spike pinned release 1.15 as evidence that an HTTP exporter was reachable, but the port shipped the AnkiDroid ContentProvider seam and the separate loopback word-audio source went in 0.9.0, leaving a verifier script with no caller and a test whose only assertion was that `scripts/health.sh` and the CI workflow still ran it. Both gate steps and the third-party notice paragraph that disclosed the probe go with it; the APK was never downloaded, embedded or distributed, so no attribution obligation is dropped.

### Fixed

- **The curation definition pane and the card it sits beside agree on which lexeme a kana front names.** The re-pinned engine scopes definitions by the token's UniDic lemma (Rule A′) on the card path, but the pane's own lookup went unscoped, so a kana front like ゆう could show one homograph in the pane and write another to the card. The bridge passes the lemma the picker already sends; a blank lemma, or one equal to the mined form, still skips the probe.
- **The Recommended resources block is translated in all eleven languages.** Eleven keys — the card title, description and both button labels, the batch and per-item operation names, the incomplete-install summary, the JPDB and Kanjium resource names, the Add-menu row and the attribution heading — existed only in `values/`, so the block a new user meets in the onboarding wizard's Dictionaries step rendered in English in de, es, fr, in, it, ja, pt-BR, ru, vi, zh-CN and zh-TW, against the README's claim of eleven interface languages. Terminology is taken from each catalogue's own dictionary, pitch and frequency terms, and the established `X of Y` progress pattern is preserved per locale, including the two that drop or widen the separator. The same pass corrects `jitendex_resource_title`, which kept a "recommended" suffix in every locale after the base string dropped it: Jitendex is not in the recommended set, so eleven languages had been labelling it the opposite of the truth.
- **Mining results no longer list routine engine diagnostics as issues.** A run that went entirely to plan could still show `Ambiguous reading review required for N word(s); current readings kept` — and five more receipts of the same kind — among the result card's issues. The desktop app files these into its Activity console as plain uncoloured text, one line among thirty; Android has no console, keeps only the engine's WARNING and ERROR levels, and renders what survives as the run's issue list, so the same line arrived as a bulleted problem, tinted `errorContainer` on a run that failed for an unrelated reason, and could even be promoted to the failure headline when the engine sent no terminal message of its own. `EngineNoticeRewriter` now drops six of them at the presenter seam: ambiguous readings, Anki duplicate skips, the WebP-instead-of-AVIF encoder note, text-only mokuro volumes, unmatched mokuro page images, and gaiji images carrying no text. Severity cannot separate a receipt from a real warning because the engine raises all of them through `show_warning`, so the rules key on content, and `test_android_localization.py` renders each vendored literal through the engine's own i18n helpers to fail closed on an `engine.lock` re-pin that reworded one. Notices that report something lost — a filter that emptied the run, a corrupt archive, media Anki refused, a resource that failed to load — are untouched.

## [0.10.2] - 2026-08-24

### Fixed

- **Mining no longer fails on collections with long note fields.** The keyset walk that closed AM-007 kept the fixed 256-note page item count and treated the page's 256 KiB first-field byte budget as a failure: any 256-note ID window averaging over 1 KiB of retained first-field text raised `An Anki known-vocabulary page exceeds the v1 text limit` and aborted the run in phase 2, so the very collection the keyset walk unblocked hit the next cliff on sentence-length first fields. The budget now ends a page early the way the item count does — the row that did not fit is not consumed and opens the next page against a fresh budget, so a page carries up to 256 notes or 256 KiB of retained text, whichever fills first. No wire or schema change: every contract layer already accepted short continuing pages, and progress is guaranteed because the 64 KiB per-field cap sits below the page budget. Reported by the same first-run user as AM-007, the day after v0.10.1 shipped.

## [0.10.1] - 2026-08-23

### Changed

- **The offline dictionary test names dictionaries (Settings -> Dictionaries).** The slot chips and the result line showed the internal slot id — a title+revision slug that collapses to `prefix-<sha256[:8]>` past 64 chars, so an imported Japanese-titled dictionary rendered as a hex-ish blob (#14). Both now show the imported `index.json` title (`sourceName`, the field the dictionary panel rows and attribution screen already display), falling back to the slot id when a stale lookup result outlives its slot.

### Fixed

- **An Anki collection over 100,000 notes no longer refuses every run.** The known-word scan built a stable traversal by snapshotting every note ID in the collection into a list and paging by index into it, with a 100,000-note ceiling bounding that list; note 100,001 raised `Known-word filtering supports at most 100000 notes in an Anki collection` and the run died in phase 2. The count was of *notes*, not known words and not Japanese ones, so a long-time Anki user crossed it on unrelated decks, and the one control they had could not help — exclusions were subtracted after the ceiling check, and the `include_known_words` bypass has no Kotlin caller. The traversal now keysets on the note ID: each page issues one `_id > lastId ORDER BY _id ASC` query for its own IDs and first fields (replacing the snapshot plus a per-page `_id IN (...)` fetch), reads one row past the page to decide whether anything follows, and the cursor carries the ID to resume after instead of an index into a retained list. `knownTotalScannedNotes` leaves `anki_limits_v1.json`, the generated Kotlin, the schema, the wire `limits` object and the adapter's cumulative check; the per-page item, byte and cursor bounds are unchanged, and the excluded-deck row budget is the walk's only remaining total. Reported by a new user on their first run; recorded as `AM-007` in the 2026-07-30 audit and confirmed there.
- **A note whose cards sit in two excluded decks counts once against the excluded-deck budget.** Each excluded deck is a separate browser search, and a note with cards in two excluded siblings comes back from both; the budget counted rows, so it charged that note once per search and could refuse an exclusion set at a fraction of the bound. It now counts distinct notes. The collection-size ceiling used to bound this walk from above, which is why it mattered less before.

## [0.10.0] - 2026-08-22

### Added

- **Download recommended resources (Settings -> Dictionaries -> Add, and the setup wizard).** One action fetches the JMdict dictionary, the JPDB v2.2 kana frequency list and the Kanjium pitch accents, which desktop has offered since its own recommended-set download and Android had no counterpart for: frequency and pitch could only arrive through the SAF picker, so a new user had to find and sideload two files by hand. No new machinery — `resource_catalog_v1.json` gains `frequency` and `pitch` kinds plus a root `recommended` id array, and the batch reuses `PinnedResourceDownloader` and the existing `resource.frequency.import` / `resource.pitch.import` ops, which take an absolute path and cannot tell a downloaded file from a staged one. Both new pins are commit-pinned `raw.githubusercontent.com` URLs with a SHA-256 and a byte length, because the catalog is frozen and compared on both sides; the upstream JPDB repository states no licence of its own, which the attribution records verbatim. The whole set runs inside one operation, one foreground lease and one journal record: cancelling stops before the next member and keeps what already landed, and each member is caught on its own so one failure never aborts the rest.
- **Fill mappings from field names (Settings -> Anki).** Selecting a note type maps its fields; selecting the same one again returns the map unchanged (`AnkiFieldMapPolicy.merge` short-circuits on an unchanged note type), so a field map saved against an older keyword table kept its gaps for good — the update above fixes nothing for anyone already set up. The new action re-runs the keyword match over the selected note type: keys the table recognizes are overwritten, keys it does not keep whatever the user picked, and a manual choice colliding with a keyword match is dropped rather than duplicated. Mirrors desktop's "Auto-Map Fields from Note Type", which had no Android counterpart — `AnkiFieldAutoMap.autoMap` existed but had no production call site at all.
- **Diagnostics report which pitch fields have a destination** (`anki.pitch_fields_mapped`). "No pitch on my cards" splits two ways — no usable source, or nowhere to put the data — and only the first was answerable from a tester bundle, since `LogRedactor` redacts every mapped field name. The line carries our own logical keys, never the user's field names, so the redaction is intact.

### Changed

- **Jitendex has no install button any more.** The dictionary panel's per-dictionary Add entries and the wizard's per-dictionary cards are replaced by the single recommended-set action, whose dictionary is JMdict. Jitendex stays in the pinned catalog — existing installs keep their attribution, their panel row, Repair on a broken slot and the startup download reconcile — but the only remaining ways to put it in a slot are its own row's Repair and a Yomitan zip import. `installCatalogDictionary` is unchanged and still owns both.

### Fixed

- **Words stop failing with "media extraction failed — see log" when animated screenshots are on.** Both tester diagnostics bundles behind the Discord reports show every failing word timing out in the animated AVIF encode — `subprocess.TimeoutExpired` at the 60s budget, `audio_failures=0` throughout — with up to all six parallel workers inside libaom at once, so each encode got a fraction of the CPU and a stochastic subset blew the timeout (worst run: 20 of 58 words dropped; an animated failure drops the word because `keep` keys on the screenshot). Encodes now pass through a two-slot gate (`_ANIMATED_ENCODE_GATE`) so a paired encode keeps roughly its solo wall time while static screenshots and audio stay on the full pool, and the libaom command adds `-usage realtime` — measured ~4x faster at equal SSIM on the shipped flag set. Realtime rate control overshoots good-mode sizes at equal CRF, so the mapped CRF carries +12 in that branch to restore size parity. The timeouts were live since animated screenshots became reachable in 0.4.x; they *look* like a recent regression because per-word progress errors were decoded and discarded (`ProgressError -> Unit`) until 0.7.0 listed them in the run summary and 0.8.3 put the first cause on the failure card — visibility, not a rate change (the second bundle shows the same timeouts on 0.6.x-era runs).
- **The curation preview no longer fails mid-run with a file-not-found error.** The run's working copy (`saf-inputs/input-*.media`) lived under `cacheDir`, which Android may clear at any moment under storage pressure — and App Info → Clear cache does the same by hand. The copy runs to multiple GiB, which is exactly what invites the reclaim; once the file was gone, the next data-source open (any seek or resume) surfaced Media3's error 2005 in the preview, Retry re-prepared the same dead `MediaItem` forever, and the ffmpeg phases behind curation were doomed on the same path. Staged copies now live under `noBackupFilesDir` (the interruption store's and resource staging's home), which only the app deletes; the lifecycle is unchanged — deleted at run end, orphans swept at startup — and the startup janitor additionally sweeps the legacy `cache/saf-inputs` root so a pre-upgrade interrupted run cannot strand a multi-GiB orphan there.
- **Senren note types get pitch accent again, and Lapis/Kiku fill their category and source fields.** `AnkiFieldAutoMap.FIELD_KEYWORDS` was a stale copy of desktop `_FIELD_KEYWORDS`: desktop `466b2047` added the plural spellings the community note types actually ship, and Android never received it. Matching is exact after normalization (lowercase, strip spaces and underscores), so a missing spelling maps to nothing at all, silently. Senren spells all three of its pitch fields plural — `pitchPositions`, `pitchCategories`, `pitchAccents` — so the engine emitted no pitch data whatsoever and the note type drew no accent; Lapis, Kiku and JPMN lost `PitchCategories` and `MiscInfo` the same way, and every note type lost `frequencies`. All five spellings are back, restoring desktop parity. Existing setups need the new fill action above; a fresh note-type selection picks them up on its own.
- **The engine golden's pitch section runs again.** `engine_golden_v2_instrumented._pitch` still imported `PitchAccentService`, removed upstream when the per-source pitch chain replaced the single-file service, so the section raised `ImportError` on execution — invisible because the instrumented replay that owns it is on the API 26 lane's UNEXECUTED allowlist. It now builds the same shape mining does (imported per-source index behind `MultiPitchAccentService`), and a host test in the secretless job re-derives the section from the committed input and compares it with the committed expectation, so the module cannot rot unobserved again.

## [0.9.0] - 2026-08-20

### Added

- **Word audio imports straight from local-audio-yomichan's `android.db` (Settings -> Audio).** The desktop add-on's "Generate Android database" file — the same one AnkiConnect-Android reads — now imports like any audio pack. The engine has carried an `android_db` pack format (metadata `entries` table plus `android` blob table, entries and audio read in place from the registered database) since the pack framework landed, but Android had no way to register one. The picker, staging and bridge now recognize a bare SQLite file by magic bytes; the database is hard-linked (streamed-copy fallback) into the published slot beside a metadata-only `index.sqlite`, so a ~5 GB import costs no second copy and no extraction. One preflight candidate auto-imports, so the flow is the same two taps as a folder pack.

### Removed

- **The AnkiConnect-Android word-audio server is no longer queried.** Since 0.7.x every run probed `localhost:8765` (AnkiConnect-Android's local-audio server) as an unconditionally injected primary expression-audio source. Most users never had that app installed: each run burned connection failures until the circuit breaker opened and ended with an untranslated "localaudio not reachable" notice nobody could act on, since the app never named AnkiConnect-Android anywhere. Word audio now comes only from imported packs — the collection archives or the new `android.db` import, which serves the same audio the server did without a second app running. The bridge's ported URL fetcher (1112 lines), the loopback-origin policy, and the localaudio failure classes in the run summary are gone with it; nothing in the app performs loopback HTTP any more. The unreleased "unreachable vs server errors" summary split is dropped along with its subject.

## [0.8.3] - 2026-08-19

### Added

- README mining demo: a looping hero GIF of a full video-mining run (source pick → word curation → mining → 65 cards created → AnkiDroid review) plus the same run linked as an MP4 with sound. Recorded on-device with scrcpy at native 1080x2336 and cut with ffmpeg; the GIF speeds curation 10x, mining 100x and the card review 3x, while the MP4 keeps everything at real time except a 50x mining pass. Example-card GIFs are hotlinked from the desktop repo, since mining output is identical on both platforms.

### Changed

- **The interface says less.** A full pass over UI copy cut roughly eighty strings to terse phrasing across mining, curation, settings, the wizard and the privacy screens, in English and all eleven translations. The recurring shapes removed: reassurance tails ("nothing is removed from Anki, and no backup is kept", "Mining remains allowed"), mechanism explanations, tutorial tone ("come back here"), and empty states that direct the user to the screen they are already on. The failed-run card now leads with the actual failure message instead of a generic "this mining run stopped" sentence that hid the cause behind Details; the four recovery confirm dialogs share one body line ("Recorded as recovery evidence."), since each body restated its own button; the curation "selections from earlier pages are already saved" line is gone. Ten unreferenced string keys deleted from all twelve catalogs. License text, the Jisho data-safety disclosure's substance, and the two exact-pinned progress strings are untouched.

### Fixed

- **Mining no longer fails with "AnkiDroid returned an invalid or failed query" when an excluded deck has no notes.** AnkiDroid's browser-search URI reports a search with zero matches by returning no cursor at all rather than an empty one — verified live against AnkiDroid 2.24.0 stable — and the known-word scan treated that null as a failed query, so any deck ticked under Settings -> Anki -> "Exclude decks from known-word scans" whose search matched nothing (an emptied deck, an empty Default deck) killed every run about two seconds in (#13). A zero-match excluded deck now simply contributes no exclusions; every other strictness check on the scan is unchanged.
- **Mining no longer reports "no usable offline dictionary" while Settings shows one installed.** The Kotlin readiness gate accepted any occupied, schema-current slot, but the engine's preflight also requires the slot's chain entry to be enabled and the index to hold at least one entry — so a dictionary unticked in Settings -> Dictionaries (or left disabled by the pre-0.7.0 "Reset resource choices" button, whose damage the persisted chain preserved indefinitely) or an imported archive whose rows were all skipped passed the UI gate and killed the run seconds in. Readiness now resolves the same chain the engine builds; an occupied-but-blocked slot gets a "Review dictionaries" prompt naming the disabled-or-empty state instead of a misleading install prompt; and the bridge refuses a dictionary import whose usable entry count is zero before publication, so a failed replace leaves the installed slot intact.

## [0.8.2] - 2026-08-18

### Changed

- **Resource imports show a moving progress bar instead of a motionless "Importing...".** Dictionaries, frequency lists, pitch accent, audio packs, known words and the UniDic install now report real counts as they run - bank files for dictionaries, MiB for the rest - where downloads already had byte progress; dictionary imports get theirs bank by bank via an engine update.

### Fixed

- **A dictionary import keeps running when you leave the app.** The import ran without the foreground service audio packs already use, so on newer Android the cached process was killed at the background CPU quota about five minutes after leaving the screen - and a large dictionary needs far longer than that on a slower phone. With no resume, every attempt restarted from zero, so the import could never land (#13, tester bundle 2026-08-18: three `EXCESSIVE CPU USAGE` kills). Catalog installs, custom imports and the startup schema rebuild now hold the resource-import foreground service and its CPU wake lease; the rebuild's hold is best-effort so startup recovery still runs where a foreground start is refused.

## [0.8.1] - 2026-08-17

### Fixed

- **A Yomitan dictionary with a long Japanese title imports again.** The archive-derived slot id introduced in 0.7.0 encodes every non-ASCII character as a `uXXXX` token, so a title of eleven or more Japanese characters overflowed the 64-character slot bound and preflight reported the archive as "not a supported Yomitan dictionary" (#13). Overflowing slugs now truncate and carry a digest of the full slug; short titles keep their existing slot ids.
- **Dictionaries installed before 0.8.0 rebuild themselves at startup instead of blocking it.** The 0.8.0 engine re-pin moved the dictionary index schema, and the startup rebuild only covered frequency lists and pitch accent, so every upgraded install sat at "an occupied dictionary slot is damaged or stale" with no way out but deletion (#13). The retained `source.zip` beside each index is now re-imported in place, and a copy the current importer refuses degrades to the slot's replace prompt rather than wedging recovery.
- **Replace works on a broken custom dictionary slot while startup recovery has failed.** Both gates on the flow were silent: the picker result waited forever for a readiness that could never arrive - and swallowed every later Add or Replace click with it - and the import itself required a ready startup that only the replace could produce (#13). Row-scoped replacement now dispatches from the failed state and a successful replace completes startup recovery, matching the existing catalog repair path.

## [0.8.0] - 2026-08-17

### Added

- The diagnostics bundle carries per-thread CPU time as `system/thread-cpu.txt`, read from `/proc/self/task` and sorted by CPU descending. A tester bundle recorded three EXCESSIVE CPU USAGE kills with nothing that could name what was busy: `exit-reasons.txt` reports the kill but no thread, and the bundle's logcat only ever covers the session Export was pressed in.
- The repository carries a code of conduct and a security policy; vulnerability reports go to a private advisory rather than a public issue.

### Changed

- The mining engine is now the one behind desktop 2.11.0, five releases on from the version this app was built against. That version's own release notes describe an audit of thirty-four areas and more than a hundred and thirty findings, and the mining changes below all arrive with it rather than being written here.
- **Words are matched by the reading the dictionary attests, not the one the tokenizer guessed.** A word whose reading the tokenizer collapsed onto the wrong entry now takes the reading its dictionary row actually carries, and a genuinely ambiguous one is flagged rather than guessed at. Because the reading decides the pitch lookup, the audio filename and the furigana, this changes those too. Whole names are also rebuilt from the line before the proper-noun and name-list filters run, so a two-kanji surname is filtered as a name instead of as two unrelated kanji.
- **Re-mining a word already on a card no longer makes a second one when the existing card carries an invisible formatting character.** Anki's own duplicate check cannot see those characters, so a card written by another tool with one embedded was invisible both to the known-words filter and to the duplicate probe, and the run reported no duplicates while adding a copy.
- **Words written in kana are classed as kana.** A long vowel mark is filed in the katakana block, so すごーい and きれー counted as neither hiragana-only nor katakana-only and slipped past both exclusion switches; the same went for katakana stems with hiragana endings such as サボる and ヤバい. Ticking both boxes now means a kanji-only deck.
- **Two spellings of the same dictionary word produce one card, not two.** 肉じゃが and 肉ジャガ share an entry, and a run that met both used to ship both.
- Parallel media workers accept 1 to 20 rather than 1 to 32, which is the range the engine now enforces. A saved value above 20 is reported beside the field instead of failing partway through a run.
- Settings fits more on the screen. The status and save chips above the categories appear only when there is something to act on - a required setup task needing attention, or a save that failed and can be retried - and the text fields, buttons and the search field at the top of the screen are all shorter. Buttons are rectangular, matching the rest of the app.
- Dictionaries, pitch accent, expression audio and frequency lists are each managed as a single priority list, the way the desktop app presents them: every row carries its own enable switch and move up and move down controls, in place of the separate card per resource. The Jitendex install prompt left Settings for the setup wizard, where the first install happens; the dictionary add menu no longer offers a catalog install for a slot that is already filled. Settings search results for these resources carry the panel headings the screen now shows, rather than the titles of the cards they replaced.
- **Mining is not ready until a usable dictionary is installed.** The engine's `require_usable_offline_provider` raises before any work happens, but readiness never checked for a dictionary and the wizard listed the step as optional, so a tester reached a READY wizard with no dictionary at all and had three runs die two seconds in. The wizard step is required, the setup status card carries a dictionary row, and its action deep-links to the catalog.
- **Importing a large dictionary is faster and asks for less free space.** The bridge copied and re-compressed an archive Kotlin had already staged, doubling the peak footprint of a multi-hundred-megabyte import; it is hashed in place instead, and the defensive bank rewrite runs only for a pathologically large bank and writes stored rather than deflated when it does. The streaming bank reader also stopped copying its whole remaining buffer after every item, measured at ~18x the cost of compacting only once the consumed prefix passes half the buffer. Reserving space for a streamed archive that is never written had refused imports that fit: a 540 MiB dictionary demanded ~3.2 GiB free where ~1.9 GiB is enough.
- Settings fields open with the value the engine would use written in them, rather than standing empty with that value named underneath. Storage is unchanged: a field left at the default is still stored as inherit, so a re-pinned engine default keeps reaching a run instead of freezing at whatever the field showed, and a value already stored that equals the current default is rewritten as inherit the next time those settings are saved.
- A missing translation is reported by the localization gate instead of failing it, matching the desktop catalogs, where an untranslated entry ships and renders in English.
- The resource priority lists read in every supported language. The twenty-four strings this cycle added for them - the section headings, the ordering explanations, the add and repair actions, and the screen reader labels on the enable switch and the move controls - are translated in all eleven locales, so no catalog carries untranslated keys.

### Fixed

- **Installed dictionaries, frequency lists and pitch sources rebuild themselves the first time the app starts after this update.** All four resource index formats changed, and the engine only reads the current one, so every installed source would otherwise have stopped working - and a pitch source or dictionary in that state stops the app reaching its main screen at all. Each import kept the file it was built from, so the rebuild happens on its own with nothing to pick and nothing to re-download. A source whose original file is no longer there is reported as needing a fresh import.
- **Word audio is no longer fetched for a word whose reading is unknown.** A word the tokenizer left without a reading falls back to its own kanji, and the local audio server answers that anyway, so 辛い could be given からい audio on a つらい card and keep it from then on.
- **A frequency bank whose number is cut by a read boundary no longer fails the whole import.** JSON's number grammar stops before a trailing `.` or `e`, so `raw_decode("1.")` returns a value rather than raising, and the reader only refilled when a number ended flush against its buffer - a literal split across the boundary left the remainder looking like trailing garbage and the bank was rejected as invalid JSON. Integers were unaffected, so this reached the real dictionaries whose banks carry non-integer values.
- **A truncated read from the file picker is named as one.** `copyProviderInput` checked only that something had been copied, so a provider that ended the stream early produced a short but plausible file the engine could only call a corrupt archive; one tester bundle carried ten such dictionary failures with no way to tell the two apart. Reported-versus-staged bytes are now recorded for every archive stage, as the audio path already did, and a definite disagreement is rejected. A provider that reports no size at all stays "nothing to check", which is legitimate for cloud sources.
- **A setup failure no longer offers Retry.** Every engine exception collapsed to one retryable kind, so a tester who pressed Retry on a missing prerequisite - which cannot change mid-run - got the identical failure back. Setup errors classify separately and are absent from both repositories' retryable sets by construction.
- Stopping a reading run while the file is still being read reports it as stopped rather than as a failure.
- The in-app mining progress panel only moves forward; the notification still shows each cycle's own count. The bar floors at the highest fraction already shown, decode progress is clamped inside the band it belongs to, and a stage that completes fills its band, so a run reads 0 -> 100 without dropping back. Reading runs use the same floor.
- The search field on the word curator no longer clips its placeholder. Its height is a floor now rather than a fixed one, which also removes the branch that skipped the clamp above a font scale of 1.3.
- The third-party notices shown in the app name libwebp and libaom, the two encoders behind animated WebP and AVIF screenshots. Their license texts have been packaged alongside since the encoders were added, but the notice listing them was a hand-copy of the repository's NOTICE.md and was never updated when they landed. A host test now compares the two files and fails the build when they diverge.

### Removed

- The Strip annotations switch in Settings > Media is gone. Sound-effect captions, speaker tags and inline furigana are always removed from subtitle text now, so the switch described a choice the engine no longer offers.

## [0.7.0] - 2026-08-14

### Added

- Animated screenshots can span the sentence audio instead of a fixed length. Settings > Media has a Match audio length switch, which the desktop app has always offered and Android had pinned off; with it on, the clip covers the line's audio including its padding, and the Max clip length field beside it greys out rather than silently losing the argument. A value left out of range behind that disabled field no longer blocks every settings write.
- Every blank numeric and text field in Settings names the value it inherits, in small type under the field. Until now a blank field looked like nothing at all and the only way to learn what the engine would use was to type something and compare the results. The value disappears as soon as you type one of your own, and an error about the field takes its place while it lasts. A test fails the build if these drift from the engine's own defaults, so a stale one cannot quietly show a wrong number.
- The mining screens warn before a run that would silently produce cards without word audio: when an audio pack is installed but no note field is mapped for word audio, and when an imported pack is unusable and will be skipped. Both are advisories — mining still starts. Until now a pack could sit "installed" while every card came out without a pronunciation, with nothing anywhere saying why.
- The end-of-run expression-audio notice covers the local packs too. A pack whose index cannot be read any more, or one that is switched on but no longer loadable from disk, is named in the notice by its pack id; those failures previously went to a debug log and every lookup just returned nothing.

### Changed

- Cards no longer carry a made-up series name in their source field. The engine composes that field as `series — episode`, and on the desktop the series is the folder the file sits in; Android has no such thing, because the file picker hands over a display name and never a parent folder, so the app substituted the name of the lane you mined from and every card came out reading "Local video — ", "Manga — " and so on. The prefix is now stripped for the video, audio, manga and subtitle lanes before the card is built, so the field holds the file's own name. A file with no usable name leaves the field empty rather than filling it with the lane label alone.
- Card tags are one field now, and leaving it blank means no tags. It was a Tags box behind an Override note tags checkbox, which existed only to distinguish "not set" from "set to nothing" — a storage detail. The desktop app has a single Card tags field reading "Leave blank for no tags", and Android reads the same way. Anyone who had never touched the setting keeps `auto-mined`, and anyone who had deliberately cleared it keeps no tags.
- Importing another dictionary asks only for the ZIP. The Stable dictionary ID field was an Android-only invention: a name you had to make up, matching nothing you could see, before the file picker would open. The id now comes out of the archive's own title and revision, the way the desktop app does it. Replacing an installed dictionary moved to a Replace action on the row of the dictionary being replaced, which is where it was reachable from anyway.
- Diagnostics has one Share button instead of three export actions. The plain-text share was a strict subset of the bundle — the same report is inside the ZIP as `diagnostics.txt` — and the separate Save was a second route to a file the share sheet already offers to save. Settings > Diagnostics accordingly loses Share tester diagnostics and Save diagnostics bundle, and the privacy notice, which had promised a save-or-share choice, now describes what the app does.
- Four settings say what they actually do. Clip length is Max clip length, because the line's own length caps it; Subtitle timing offset is Default subtitle timing offset, because the per-file preview overrides it; the regex filter applies to subtitles rather than "video subtitles", since reading lanes use it too; and the settings-file description names what a saved file leaves out — installed resources, verbose logging, update preferences and setup progress.
- Controls that misreported their own state have been corrected. The bundled word-list switches showed themselves on with no file installed while the engine was being told they were off; the regex presets added a pattern without switching the filter on, so nothing happened; and three labels described behaviour the engine does not have.

### Removed

- Reset Anki target and Reset resource choices are gone from Settings > Reset. Neither did anything worth keeping: Reset Anki target cleared five fields that the setup flow asks for again anyway, and Reset resource choices did not restore a working configuration at all — it wrote every installed resource back as explicitly disabled, which left mining with no dictionary at all until each one was switched on again by hand. Restore mining defaults, which does work, stays.
- The Stable dictionary ID field is gone, along with Override note tags, Share tester diagnostics and Save diagnostics bundle. Each is described under Changed above; nothing they did is now unreachable.

### Fixed

- Spending a long time choosing words no longer loses the run. The foreground work that carries a mining run started when the run did, so the whole time you were reading through candidates it was burning the budget Android allows that work — and on a long session the system ended it before a single card had been written. It now starts when you confirm your selection. Two related failures went with it: a run that could not start that work at all sat there looking alive and never finished, and a run that had already got as far as writing cards could report itself stopped when the background service shut down.
- A finished run says what went wrong. Problems hit on individual words were collected and then discarded, so the summary listed nothing and a failed run showed a bare "mining failed" with no reason; reading runs threw away their per-passage errors the same way. Both are now listed in the run summary, and the first one is used as the failure message when the engine offers none.
- The word curator previews the audio the run will actually use. On a dual-audio file it played the English dub while the mined clip came from the Japanese track — with both default flags cleared, as most releases ship them, nothing was left to break the tie but the phone's own language. A Japanese track this device cannot decode used to play as silence, because a decodable dub hid the problem; it now says which codec is unsupported. Retry reloads instead of only clearing the message, and a failure during an audio-only preview shows a message and a Retry button at all.
- Japanese text matches however it was typed. A word entered with a combining dakuten rather than a precomposed character matched nothing: not in the curation search, not in the known-words search or manager, not in dictionary lookup, and not in an imported word list, whose entries were then never treated as listed. An imported known-words list had a second version of the same problem — variant kanji and other spelling differences meant words you already knew came back as candidates and became duplicate cards. All of these are normalised to one form now.
- A dictionary lookup that fails is retried. One failure marked the word as having no definition for the rest of the session, however many times you came back to it. An unusable reply from the online lookup was re-fetched on every later occurrence of the word instead of once per run. A lookup could also miss an entry that was in fact in the imported dictionary, and a word with no entry showed an error where it should have shown an empty definition.
- Select visible and Select whole page count only the words they can select. Both included words already marked as known, so the number on the button was larger than the number of words it selected, and the whole-page option could be offered when everything extra on the page was already known.
- An import that succeeded is no longer reported as failed. The dictionary, frequency, pitch, audio-pack and known-words imports all refreshed their list afterwards, and a failure in that refresh was announced as the import failing — with a Retry that ran the whole import again and installed it twice. The import now stays done, the message says the list could not be refreshed, and Retry only refreshes. The known-words preview also stayed on screen with the file still awaiting confirmation, so confirming again re-imported the same words; it closes as soon as the words are stored.
- Imports cannot be started twice or lost halfway. Tapping an import button twice opened two pickers and one of the imports silently did nothing. Rotating the phone or leaving the app while choosing which pack to take from a multi-pack audio archive lost the dialog and the entire import; the choice now comes back with the app. Abandoning that choice left the chosen location behind, so a later audio import could bring in the wrong pack. An import killed by the system left the file still shown as selected with its access still held; both are cleared at the next start.
- A multi-gigabyte archive is copied once, not twice. After you chose which pack to import from a multi-pack archive, the app copied the whole thing again from the picked file — a long wait, twice the space, and a plausible way to run out of it. The copy made while scanning the archive is reused.
- Cancel during a resource download takes effect immediately. It used to leave the transfer in place until the network gave up on its own, which on a stalled connection never happened, and then usually reported a network error rather than saying the download was cancelled.
- A long import no longer brings the app down. An import running past the limit Android sets for that kind of background work killed the app outright; it is now cancelled cleanly and reported. Starting another import just as one finished could remove the progress notification and let the device sleep, stalling the new import. An import that could not put up a notification at all ran anyway, unprotected, and could be killed the moment you left the app — it now refuses to start and says so.
- Running out of storage says so. Import failures blamed the file instead — "the pack's index could not be read", "import failed" — and building a diagnostics report gave a generic build failure. All of them now name the device's free space as the cause.
- Oversized and malformed archives are refused before they can do damage. A tar audio pack was unpacked until the running total crossed the limit, filling the device on the way; a zip declaring an enormous number of files was expanded in memory before any limit applied; a dictionary containing one unbounded record buffered it whole; a manga page-text sidecar with a huge internal structure was loaded entire; and an archive whose listing understated its own contents passed the size check and then stalled while opening. Each is now measured or counted first. A subtitle file too large to handle is likewise refused with a message rather than freezing the timing view or the curation player first.
- Archive problems are named rather than guessed at. A zip made with unsupported or password-protected compression failed with a generic error while the app was still reading its name, and now says to re-create it with standard compression and no encryption. A manga archive whose page-text sidecar — or the folder holding it — begins with a dot was refused as containing none; only operating-system junk entries are skipped now. An archive holding several sidecars silently used whichever sat at the top level, which could be the wrong text for those pages, and now stops and says there is more than one.
- A resource that will not load can be repaired or removed. An audio pack whose index became unreadable disappeared from the list entirely, so it could be neither seen nor deleted; it is listed as unavailable now. Reinstalling a bundled dictionary over a broken one did nothing at all. Deleting the broken resource made the startup banner go away while the word lists stayed unrecovered and abandoned downloads kept their space until the app was restarted, so the banner now clears only once the app has actually recovered. A frequency list the app could not fully read reported a failure and then turned up installed after a restart.
- An audio-pack import interrupted by power loss no longer leaves the pack listed with empty or truncated audio files inside it. The audio is flushed to storage before the pack is published, so a pack that appears is complete.
- Size and resource errors are shown in your language. The too-large message used English internal wording, formatted sizes with a dot whatever the phone's number format, and called a custom dictionary "resource".
- A settings file restores what it recorded. Any setting the saving device had never touched was left at whatever this device already had, so the restored configuration did not match the file; those are reset to their defaults now. The dictionary, frequency, pitch and audio-pack orders came back pointing at resources that are not on this device while installed ones were left out of the chain entirely — each saved entry is now matched to the equivalent installed resource, keeping order and on/off state, with anything ambiguous restored switched off and anything else installed added switched on. A corrupted or wrongly-encoded file used to apply its garbled text silently and is now reported as malformed. Exporting just after changing a setting wrote the previous values, and exporting or loading from a slow or offline cloud location hung indefinitely.
- Settings values that could not be entered, or that broke a run later. On a phone whose number format uses a comma, the numeric keypad types a comma and the field rejected it as an unfinished number, so the subtitle offset and its neighbours could not be typed at all. Typing anything non-numeric wiped the saved value back to the default rather than falling back to it. An overlong deck name, note type, field name or tag list saved without complaint and then failed card creation in the middle of a run. A subtitle filter with nested repeated groups was accepted and then froze mining on the first long line.
- Settings search and the jump-to-setting links land on the right card. A jump made while a search was active landed on the wrong one, and a second jump within the same category did nothing at all. A result whose card could not be located dropped you at the top of the category rather than leaving you where you were, and the target-deck result went to the wrong card. Search also offered settings that do not exist on this device — the dictionary lookup test with no dictionary installed, the tokenizer-data install when it is already installed, dynamic colour on older Android — and the theme entry was labelled with the wrong title. The buttons on the mining screens that send you to Settings now scroll to the card they are about instead of the top of the screen.
- Settings screens keep their state. The note type, card type, field mapping and marker-field choices stayed tappable while a save was still running, and tapping one did nothing visible. Rotating the phone, or returning after Android had evicted the app, closed the confirmation dialogs for the known-words reset, the settings reset and Anki recovery, quietly abandoning the action. The known-words manager said "no known words" while the list was still loading and while an import or removal was running, and offered no way to cancel that job; Remove deleted an imported word list with no confirmation at all. The button that unhides installed bundled dictionaries appeared only when the list was completely empty, so a mixture of installed and not-installed ones left no way back to reinstall one. Theme swatches are announced as radio options by screen readers.
- AnkiDroid is not declared missing when it is installed. An unexpected error during the check — as opposed to a clear answer that it is absent — reported it as not installed and offered an Install button; it now says the check did not complete and offers to try again. If access is withdrawn or AnkiDroid's external API is switched off mid-run, the run says which of the two happened rather than reporting a vague unavailability.
- Cards whose media file names contain punctuation are created. A dictionary image or audio file with a quote, colon, space or accented character in its name was refused outright and the run reported a media error. Acknowledging a leftover-media item in the Anki recovery list could also report a failure immediately after the acknowledgement had in fact been applied, leaving the item looking both failed and handled.
- The app's private storage stops growing run after run. The internal records for audio and images already attached to cards, and for media you had acknowledged, were never cleared, so space use rose with every run and never came back down. They are now cleared with the rest of a completed run's history.
- Word audio no longer collides between words or disappears for long ones. Two words whose text reduced to the same file name shared a single cached clip, so a card could be built carrying another word's pronunciation, and changing audio source kept serving the old source's clip; each word, reading and source combination now gets its own. A word or reading long enough to produce a file name the storage layer refused meant its audio silently never reached the card.
- A file picked from cloud storage cannot hang the app. A copy that stalled mid-transfer sat there preparing forever, with cancelling and leaving the screen having no effect and further attempts piling up behind it; it now gives up when data stops arriving, and cancelling ends it at once. After a read timed out, the next pick or import hung with no progress and no error because the abandoned read still held the only worker.
- Replacing a picked file releases the previous one. Swapping a video, subtitle or manga archive for a different file held on to access to the old one indefinitely, and past the per-app limit Android sets, newly picked files simply stopped being remembered.
- The timing preview uses the file you picked. Test timing stayed tappable while a replacement was still being opened, so the preview ran against the file being replaced; opening it just after a swap could show the previous file, or one no longer selected at all; and a file picked while the preview was open swapped it out from underneath. File picks are now ignored while the preview is up.
- An update check that fails is reported as failed. A server error or an unreadable answer said you were up to date and cleared an update it had already found. Unreadable update preferences made the app check even with checks switched off and re-offer a release that had been skipped. A check that kept failing — offline, typically — retried on every launch instead of once a day, and tapping Check for updates while the automatic check was running fired a second request rather than joining it. A storage write refused while saving the update preference could bring the app down.
- The progress display reflects the run in front of you. The phase indicator appeared at each new phase and vanished as soon as work inside it began, and the bar carried the previous phase's counts across the boundary. A phase announcement left over from a cancelled or earlier run could also land on the current run's display.
- One failed check no longer switches animated screenshots off for the whole session. A single hiccup while testing whether the device could produce them was remembered as a permanent answer and every later card silently got a still frame.
- Cancel stops a run promptly. Cancelling while a definition was being fetched online kept the run alive until that lookup finished — about ten seconds each, and far longer on a stalled connection.
- When the engine cannot start, the app says so. The mining screens claimed it was still starting up and offered a button that could not fix anything, and the wait never ended; they now say the app has to be restarted.
- The setup wizard waits for its own save. It could close while the settings were still being written and never report a failure, so the settings were quietly not applied.
- Pasting a large amount of text into the curation search box or the settings search box no longer crashes the app when the screen is rotated or the app is restored from the background.
- Dictionary definitions copied onto cards no longer carry clickable links out to the web. The wording is unchanged; only the link target is removed.
- Building a diagnostics report cannot hang. A device-log capture that stopped responding never finished; it is now cut off at its time limit and the report completes without the log tail.
- A local audio server that stops answering no longer stalls the run for its full 30-second budget on every word. After three words fail in a row on timeouts or refused connections the run stops asking it and goes straight to the installed packs; audio already fetched keeps being served, and the skips are counted in the end-of-run notice.
- Expression-audio fetches no longer rescan the entire audio cache after every successful download — on long runs the rescans compounded and also defeated the cache's own index, so each word got slower than the last.
- Picking a resource file from a provider that refuses lasting access — some cloud storage and file-manager apps do — now says exactly that and suggests picking the file again with the system Files app, instead of the generic "the resource operation did not complete". A provider that stops responding and an item that is not a readable document get their own messages too.
- An audio-pack archive in which no pack could be detected sometimes reported an opaque protocol error instead of saying no pack was found in it. A dictionary import that failed while staging the archive also described what it was copying as a generic "resource".

## [0.6.0] - 2026-08-07

### Added

- Installed dictionaries, pitch sources, frequency lists and audio packs can be removed. Each import card on the Settings screen now lists everything it has installed, with its slot id and entry count, and a Remove button beside each one; removing asks for confirmation first and deletes only from this device, never from Anki. Until now nothing could be uninstalled, so a file imported twice under slightly different names left two copies with no way to get rid of either. This is also the way out of a resource that will not load: a broken slot blocks mining and says so on startup, and removing it now repairs that without clearing the app's data. UniDic has no Remove button — the tokenizer is what the whole app runs on.

### Changed

- The long lists in Settings start folded away. A deck list is as long as your collection, and on a phone it buried everything under it and put a checkbox under your thumb on the way past. The decks to exclude from known-word scans, the dictionary, pitch, audio pack and frequency orders, and the bundled word sets each show a single line now — the name and how many of them are switched on — which opens the list when tapped. A list with nothing in it stays open, so the reason it is empty is still on screen.
- Dictionary definitions are drawn in the colours of whatever theme the app is set to. Until now they were rendered as the dictionary shipped them — black text on white — which on a dark theme meant a white slab in the middle of the screen, and a white flash on every word before it filled in. An imported dictionary's own styling of its entries is left alone, the way Yomitan leaves it, so the parts a dictionary colours on purpose still look like that dictionary. Applies to the definition pane while curating and to the preview in Settings.
- The mining screens give more of the phone to the words. The curation search box and filter row fold behind a chevron, Continue and Cancel sit side by side rather than stacked however narrow the phone is, the bottom navigation bar is shorter, and the tab screens no longer carry a title bar that only repeated the name of the tab already highlighted below it. Everything here reverses itself at large font scales, where the roomy layout is what keeps labels readable, and screens you reach from a tab keep their bar because that is where the back arrow lives.

### Fixed

- A dictionary definition longer than its pane could not be scrolled — the drag was taken by the word list underneath, so anything past the first few lines was unreachable. Definitions scroll on their own now, and the list still scrolls when the definition has nothing left to show.
- An audio pack downloaded as a `.tar.xz`, `.tar.gz` or `.tar` archive can be imported directly; only `.zip` worked before, and the packs are not distributed as `.zip`. Two ways of getting it wrong now say what happened instead of failing blankly: picking the `.torrent` file rather than the archive it downloads, and a file provider that hands back something other than the archive's own bytes — the second is answered by copying the archive to the device and picking it again. The import card names the formats up front.
- An audio-pack import interrupted while it was still examining the archive — the app killed, the phone rebooted — left its half-extracted working files on disk and no sign of them anywhere in the app. The interrupted import is now noticed on the next start, its leftovers are deleted, and it is reported with an offer to pick another archive.

## [0.5.0] - 2026-08-06

### Added

- The app speaks eleven languages. German, Spanish, French, Indonesian, Italian, Brazilian Portuguese, Russian, Vietnamese, Simplified Chinese and Traditional Chinese join English and Japanese, worded to match the desktop version so the two clients read alike. The app follows whatever language the phone is set to; on Android 13 and newer it also appears in the system's per-app language list, so it can be set to a language of its own. Notices produced by the mining engine itself are still English in every language.
- The app can tell you when a newer version has been released. Sideloaded builds have no update path, so once a day it asks GitHub whether a newer release exists and says so on the Settings screen. It never downloads or installs anything, a version you are not interested in can be skipped, and the whole check can be switched off in Settings > Diagnostics.
- The app carries the 29 colour themes the desktop version ships, and can follow the phone's own light/dark setting. Settings holds a light theme and a dark theme separately, so following the system swaps between the two you chose rather than between one fixed pair. On Android 12 and newer the app can instead take its colours from the wallpaper.
- Settings can be searched. Typing part of a setting's name — or of the explanation under it — lists the settings that match, in whatever language the app is showing, and picking one opens the tab it lives on and scrolls to it. Adding words narrows the list rather than widening it, and a setting whose name you typed is ranked above one that merely mentions your words.
- Settings can be saved to a file and loaded back. The file is plain JSON and carries everything on the Settings screen — the Anki target and field mapping, every filter and media option, and the order you put your dictionaries, frequency lists, pitch sources and audio packs in. It deliberately does not carry which resources are installed: on a new phone, import the packs first and the saved order attaches itself to them. Loading a file only changes what the file mentions, so a file written by an older version is safe to load, and anything it asks for that this version cannot use is skipped and counted rather than failing the whole load.

### Changed

- The default look is now the same indigo the desktop app opens with, so the two clients open looking alike. The teal the Android version used until now has been retired rather than kept under a name, so anyone who had not chosen a theme will see the new colours after updating; the theme list offers twenty-nine alternatives, several of them close to the old palette.

### Fixed

- Local audio stopped being added to cards for any word that had been mined before. The first time a word was mined its audio attached normally; every time after that the card was created silently without it, with no error and nothing on screen to explain it. The app was reserving each media filename permanently, so the second attempt asked for a name the first one still held. Only audio from local packs was affected, because it is the one file that is byte-for-byte the same every run — screenshots and sentence audio are re-extracted each time and never collide. Words already blocked this way work again on the next run; nothing has to be reimported or reset.
- A note-type field whose name contains a hyphen — `Sentence-Audio`, `Expression-Furigana` — was auto-mapped on Android but not on the desktop app, so the same note type produced two different starting field maps. Android now reads field names the same way the desktop app does. A hyphenated field is no longer filled in for you; pick it once from the field mapping and the choice is kept.

## [0.4.1] - 2026-08-05

### Fixed

- Animated screenshots no longer fail every word on most phones. The AV1 encoder in the bundled ffmpeg was built assuming the newest ARM instructions exist on every device, so on anything below the 2022 flagship generation the encoder crashed on its first frame, every word lost its clip, and the run ended with "Media extraction failed for all words". The encoder now checks the CPU at runtime and uses the fastest instructions the phone actually has — newer phones keep their speed, older phones now work.

- The audio collection was still rejected at import, this time by an index-file ceiling. The nhk16 pack's `entries.json` is about 42 MB and the importer capped JSON members at 32 MB, so picking the archive failed immediately — reported as "The archive holds more data than this device can import" however much free space the device had. The ceiling now clears the real collection with room to spare, and an archive the importer does refuse is named by what actually tripped: a single oversized file, too many files, or expanding past the size an audio pack may reach — free space has its own message and is only blamed when it is the cause.

## [0.4.0] - 2026-08-05

### Added

- Audio can be mined on its own. A new Audio tab takes an audio file and a transcript and runs the same pipeline the video lane does, with the audio-only word curator playing the line rather than showing a frame. A note type that maps Picture but not Audio is called out before the run starts, because that is the one configuration where an audio run keeps a word only if the file carries embedded cover art.
- Reading material can be pasted rather than picked from a file. The reading screen takes either a document or pasted text, and switching between the two keeps both, so a paste is not lost by looking at a file. The paste is held in memory for the life of the screen only and is never written to saved state — pasted text can be a password.
- The card image can be a short looping clip of the line rather than a single frame. It is off by default, and turning it on exposes clip length and quality. Clips are slower to mine than a still and the media is several times larger, which the setting says plainly. Android stores the clip as AVIF where the platform can name that format and WebP everywhere else — the app decides, because a file the platform cannot name would be stored by AnkiDroid as an unusable `.bin`.
- The word curator's video preview carries its own software decoders, so files the phone's hardware cannot play — 10-bit anime H.264, 10-bit HEVC, VP9 profiles, DTS/TrueHD audio — play in the preview just as they mine. Hardware decoding is still preferred where it works.

### Changed

- The word curator was rebuilt around the list. A word row now reads as a word above its own metadata instead of one run-on line; the heading, search, filter, sort and bulk actions are pinned above the list as a single block rather than scrolling away with it and costing a fifth of the screen; the screen opens with nothing expanded and a header collapses again on a second tap; an expanded word renders as one continuous card; the mined form is highlighted inside each example sentence rather than repeated as a label above it; a re-sort returns to the first result instead of jumping to wherever the old row landed; and at large font scales the video preview folds away so the controls stay reachable.
- Importing a resource asks for the file first and works the rest out. Known-word lists no longer ask for a format — the parser already detects JSON, CSV, TSV and plain text and reports what it found, and the two entry points that disagreed on this now behave the same. Frequency and pitch imports derive their display name and format from the document that was picked, rather than demanding both before the picker will open. An audio pack derives its internal ID from the archive itself, so a pack no longer has to be named by hand before it is opened.

### Removed

- The permanent Re-check action on the note type is gone. Note type, field mapping, card type and marker edits already re-verify the target, and an inline Retry still appears when a target check actually fails.

### Fixed

- Local audio packs could not be imported from the collection people actually download. That collection is a single `.tar.xz` holding jpod, nhk16, shinmeikai8 and forvo: the picker greyed the file out entirely, the importer accepted only a ZIP containing exactly one pack, and its member ceiling sat below the collection's own entry count. Archives are now read as tar or ZIP whichever way they are named, an archive holding several packs asks which one to take and extracts only that pack, and a rejection says which of the three things went wrong instead of one message for all of them.
- A large audio-pack import no longer dies when you leave the app. It runs under a foreground service holding a wake lock, because the import has no resume — an interrupted one starts again from zero. The import itself is also considerably faster: it no longer forces a disk sync for every one of a hundred thousand media files, nor resolves the full symlink path of every row in the pack index.
- Dictionary media in AVIF format was stored as `.bin` on every device, including ones that handle AVIF. The format a media file is saved under is now decided from the device's own capabilities rather than fixed at build time.
- A video the device could not decode left the word curator's preview as a silent black rectangle — mining worked, the preview just showed nothing. The preview now names the codec the device cannot play and offers a retry, and a playback error no longer leaves the player dead for the rest of the run.
- A `.csv` frequency, pitch or known-words file was greyed out in the file browser on some devices, because Android types that extension as `text/comma-separated-values` and the import filters did not carry that spelling. The filters now accept text of any kind plus the spreadsheet types a wildcard cannot reach.
- A subtitle file the app cannot read was accepted when it was picked and only rejected later, after the video had already been copied. Both the picker and the run now apply the same rule, so the rejection arrives immediately.
- "Skip for now" in the setup wizard needed two taps: the button raised a confirmation the button itself already stated. It closes the wizard on one tap now, while System Back still confirms, since skipping is remembered and an accidental Back would suppress onboarding for good.

## [0.3.0] - 2026-08-03

### Added

- The word curator shows the dictionary entry for the word you are looking at, so you can decide whether it earns a card without leaving the screen. It reads the same offline dictionaries that build the card, never the network, and says so plainly when a word has no entry. Where a word has no entry of its own but its dictionary form does, the entry is labelled with the word it actually matched rather than quietly standing in.
- A word can be marked as already known from its row in the curator. Marked words drop out of the current run and are written to the known-words list when you confirm the review — cancelling at any point, on any page, writes nothing.
- Word and sentence can be copied from a curator row. The sentence copied is the one you have selected for the card, not the first alternative.
- The word curator keeps the video pinned above the list and seeks it to the sentence you are looking at, so a word can be judged in context instead of from its text alone. The player shows the subtitle line for the position it is at, can be collapsed when the list needs the room, and plays the copy of the video the run itself is cutting from. A source the storage provider will not let the app seek reports that the preview is unavailable and leaves the rest of the curator working.
- Subtitle timing can be overridden for a single run from the mining screen, leaving the default in Settings alone.
- Subtitle timing can be tested before mining starts: the video plays against its subtitle cues, the offset can be nudged in tenths of a second and compared against the unshifted timing, and the offset you settle on is carried into the run.

### Fixed

- The engine's notice for words dropped before the curator no longer reads "Skipped N words", which contradicted the run's own skipped-and-new count for words that never reached the curator at all.

## [0.2.1] - 2026-08-02

### Removed

- The duplicate-cards setting is withdrawn. It shipped in 0.2.0; mining skips a word that already has a note anywhere in the collection again, with no way to turn that off. The deck-scoped duplicate machinery the setting drove — the deck-scoped known-word scan, the exact-deck create scope, and the deck-scoped duplicate probe — is gone with it, so the collection-scoped scan is the only one left. Existing preferences shed the retired key on first launch.

### Fixed

- Words with several pitch accents no longer render the accents fused into one unreadable run in the pitch graph and pitch text fields; the accents are wrapped as a numbered list, matching Yomitan's own export. (#7)

## [0.2.0] - 2026-08-01

### Added

- Settings can build a redacted multi-file diagnostics bundle, save it as a ZIP, or send it through Android's share sheet. The bundle includes the app's own logcat records but never another app's logs.
- A verbose diagnostics logging setting raises the level for this app's own Kotlin and Python records only, and reverts itself after seven days so a switch left on cannot rotate away the run it was meant to capture.
- A diagnostics bundle records in its manifest that the log sink was disabled, and by what, so an empty log file can be told apart from a quiet one. The bundle also reports whether the shipped ffmpeg and ffprobe binaries answer, and summarises the warnings a run's engine raised.
- Subtitles can be filtered by a regular expression before mining, with the desktop's presets available as a starting point. Patterns are checked as they are typed against the same length and unbounded-repeat limits the desktop enforces.
- Bracketed subtitle annotations — speaker labels, sound effects — can be stripped before the text reaches the tokenizer.
- Word lists: a blacklist and a whitelist can be imported from a plain-text file and enabled independently. The file is validated as UTF-8 and kept by the app, so the engine re-reads it at the start of every run.
- Duplicate cards can be allowed explicitly, rather than always being skipped.
- Note types built on the JP Mining Note conventions can be marked as such, so the engine writes its marker field instead of guessing from field names. The conventional field is preselected when the note type has it.
- Pitch accent is a multi-source resource now, with its own priority chain, per-source validity reporting, and an identifier derived from the display name — so a second import lands beside the first instead of replacing it.

### Changed

- The vendored Japanese mining engine is re-pinned to current desktop, which brings the pitch accent source chain, the corrected Unicode normalisation for stored known words, and the fixes accumulated upstream since the previous pin.
- Mining progress composes each stage's fraction inside that stage's band, so the bar advances once from empty to full instead of restarting five times per run.
- Diagnostics records follow an eight-kind severity and volume taxonomy: INFO is limited to phases, user actions, and external batches; per-item detail is DEBUG-only. Exported Kotlin and Python logs share one line grammar, with TAB-prefixed throwable continuations.
- Python log timestamps now use UTC ISO-8601 with millisecond precision and a trailing `Z`, matching Kotlin logs so the two files sort into one timeline.
- Duplicate mode looks for known words in the target deck rather than across the whole collection, which is how the desktop scopes duplicates. The scan collects at most 100,000 notes from that deck, the same ceiling every other scan holds, and separately gives up on a deck tree wider than 1,000,000 cards: `deck:"Name"` reaches subdecks too, and their rows are read only to be discarded. Decks excluded from the scan are subtracted from it rather than counted into it, so they hold a budget of their own instead of consuming the target's; the whole walk is given the five-minute deadline that bulk reads get, not the thirty seconds an interactive read holds; and a collection over any of the three ceilings is reported as a condition of that collection, naming what it exceeded, instead of surfacing as "Unexpected error" with a stack.
- A run parked in curation releases its CPU wake lock while it waits for an answer and takes it again on confirmation, so a long read through the candidate list no longer holds the device awake for nothing. The foreground service stays up throughout.
- Checking a media batch for colliding filenames decides each pair by inspection and runs its full sweep only for a real collision, where the sweep's reason is needed. The sweep ran for every pair before, inside the write transaction and with every other writer waiting behind it.

### Fixed

- Staging progress is labelled and scaled as what it is. A copy reported its bytes as items in the notification and carried no unit at all on the reading screen, and once labelled, a subtitle file read "0.0 of 0.0 MiB"; the scale is now picked from the total, so small sources report in bytes or KiB. The notification and the mining screen share that choice, and redraws are coalesced to one per rendered percentage point instead of one per 256 KiB of copying.
- Resource imports over the storage picker bound how long the provider may stall rather than how long the whole transfer takes, so multi-gigabyte imports that failed after sixty seconds now complete. A provider that has genuinely stopped responding still aborts the import.
- Importing an audio pack with too little free space says so, instead of refusing the file against a one-byte size limit.
- A settings store that cannot be read no longer terminates the app at launch. Mining stays blocked with the reason it already reports, and Settings still leaves its draft unloaded so nothing on screen can overwrite recovered preferences.
- Resetting an interrupted run clears the record whichever screen wrote it. One record covers both lanes, so a reading crash left the mining screen refusing every start behind a reset button that did nothing, and the other way round.
- The AnkiDroid mutation journal deleted the same resolved remediation twice while pruning old records, and the resulting failure was raised from the database's open callback, where nothing catches it. Every later open replayed it, and the AnkiDroid connection stayed broken until app data was cleared.
- Diagnostics export no longer disables logging for the rest of the session when a snapshot fails, rebuilds its bundle when the staged file has since been pruned rather than failing every retry, and keeps redaction to user text: a record's own keys and enumerated values are sealed first, so a `key=` shape inside a quoted value can no longer rewrite the structure around it. An Activity recreation during an export opens one save picker rather than a second over the first.
- A word-list pick survives process death, and no longer displaces an import — or a pick for the other list — already queued and waiting on startup recovery.
- The app shell behind the onboarding wizard is inert. TalkBack could swipe past the wizard onto the navigation bar and activate it, and keyboard focus could search into the screens behind it.
- A resource operation cancelled while it was already committing reports plain cancellation, instead of a delivery failure offering to retry work that had finished.
- A media read that passes its deadline cancels its worker rather than leaving it blocked on an unresponsive provider for the rest of the session.
- Cards a filtered deck has borrowed from the target deck count as known. `deck:"Name"` reaches them, but they come back carrying the filtered deck's id, so a Custom Study session made its own notes look unmined and they were offered and written again as duplicates. The pre-insert duplicate check missed them for the same reason.
- A media asset left quarantined by an earlier run degrades that one row instead of failing the whole run. Recovery ran before the batch existed to degrade into, so the call after a quarantine died outright — the same failure as issue #6, one call later (#6).
- A note whose creation is rolled back fails on its own. A full or locked database ended the entire batch, where every other fault there fails one row.
- A settings reset that cannot be applied keeps its dialog open and says why, instead of closing having reset nothing and reported nothing.
- Speech synthesis uses any installed offline Japanese voice rather than only the system default, ignores voices the engine reports as not installed, and reserves "install a voice" guidance for a genuinely missing one — an engine failure or a slow start says that instead.
- Downloaded and cached expression audio is validated with the bundled ffprobe and bounded by one deadline across both the lookup and the download, so a stalled source cannot hold a run open indefinitely.
- A provider fault that cannot be attributed to a note now carries its stack into the diagnostics bundle. It carried only an opaque identifier, and the frame that identifier named is minified out of a release build, so the throw site could not be found from a bug report.

## [0.1.8] - 2026-07-29

### Fixed

- Pitch accent overlines covered every mora on note types that draw the mora box unconditionally and hide low mora with `border-color: transparent`, because the engine inlined a colour on low-mora lines and an inline style beats an author declaration. Nothing is declared on those lines now, so no note type's own styling can be defeated by it (#5).
- Mined media keeps its real extension for the remaining formats a run can produce: downloaded expression audio beyond mp3 and opus, every local audio pack format, Android speech synthesis output, and dictionary media such as pitch accent graphics. Two formats the platform cannot name a file after are staged neutrally rather than under a name that would still land as `.bin`, which extends the fix released in 0.1.6 (#2).
- Settings deep links land on the card they name; a conditional card appearing above the target no longer shifts it.

### Changed

- Sentence deduplication is off by default. It keeps one word per sentence and runs before curation, so it withheld candidates that were never shown.
- The Setup category is gone. The Japanese tokenizer card moved to Diagnostics and appears only when it is missing or failing, instead of a healthy install presenting itself as a fault report with a repair button.
- Installed bundled dictionaries and healthy resource inventories are hidden, leaving the dictionary, frequency, audio, and pitch cards to show only what is missing or broken. Inventories duplicated what the priority editor already listed; the broken case is the only one that added anything.
- A frequency import derives its identifier from the display name instead of asking for a lowercase slug.
- Replacing an existing resource is confirmed in a dialog raised before the import starts, rather than by a checkbox about a collision that was not visible and, on the pitch card, named an identifier that does not exist.
- The settings category tabs are denser, with fades marking the tabs off screen.

## [0.1.7] - 2026-07-28

### Changed

- The mining, Anki, and resource screens drop their explanatory prose and keep only what a control does not itself convey; headings name the screen they belong to, using the desktop application's terms.
- Settings rows are a single line with a 48 dp target, supporting text appears only while a field is invalid, and the eighteen-field note-type mapping collapses behind a summary that opens itself when the mapping is wrong.
- Passive containers are flattened: section, panel, and card borders are gone from groupings that carried no meaning, and six phase headings share one style instead of six.
- Spacing, layout, and motion come from shared tokens, action buttons are styled by what they do rather than all alike, and navigation transitions use the 150 ms/90 ms motion pair instead of the framework's 700 ms cross-fade default.
- The Japanese catalogue is complete apart from brands, file formats, and format-only templates; strings no source referenced are deleted from both catalogues together, and two "(s)" pseudo-plurals became real plural resources.
- The subtitle series field no longer performs a synchronous disk write on every keystroke.
- Candidate rows resolve their include and exclude labels once per composition, restoring the per-row scroll cost that splitting the row had regressed.

### Added

- Resource progress gains a finalizing phase for commit and publish work, and both progress models carry a unit, so term-bank counts no longer render as megabytes.
- Staging a file over the storage picker reports bytes copied, so a large video shows its copy progress instead of a static preparation message.

### Fixed

- The reading staging root sent the canonicalised cache path while the framework hands out the `/data/user/0` symlink, so every staged reading path failed the bridge's containment check and the run died encoding its own request. This affected text, EPUB, subtitle, and Mokuro sources alike, not only `.cbz` (#3, #4).
- Local audio packs were rejected by a fixed 2 GiB import cap that sat below every large pack. The cap is now free space, checked against the size the picker already reports rather than after streaming multiple gigabytes, and the archive reads in place, dropping the import peak from roughly three times the archive to twice.
- Archives that are too large, damaged, unsafe, or in an unsupported compression format report an actionable message instead of an internal code.
- Engine progress descriptions embed mined terms and were forwarded verbatim into the foreground notification, which the system can surface on a locked device. The text channel is removed rather than filtered, so no future call site can reintroduce it; notification bodies come from application resources and trusted counts.
- The whole candidate surface was a single checkbox-role toggle, so tapping a word to read its sentences excluded it. The row now opens the detail, the checkbox alone includes and excludes, and each is a separate 48 dp labelled target.
- Select all and deselect all silently spanned the entire page even while a search showed one row. The visible action is now scoped to what is shown and preserves hidden selections, with page-wide selection kept as a separately named action.
- Resource progress published a completed phase's size as the next phase's completed and total, so a 15 MB archive expanding into 170 MB sat behind a full, motionless bar. Counts are now phase-local and render as indeterminate motion until a phase has numbers of its own.
- Code shrinking renames application classes, so fault digests named a lambda and needed a mapping file to read. The digest now reports the topmost frame whatever its package, and bridge failures name the invariant that was rejected.

## [0.1.6] - 2026-07-24

### Changed

- The interface has been reworked end to end. A shared visual system (colour, typography, shape, spacing, and motion tokens) now drives every screen, the bottom navigation uses real icons instead of text in the icon slot, and all screens share one destination-aware app bar instead of each owning its own chrome and titles.
- Vocabulary curation is compact and navigable: candidates render as searchable, filterable, sortable rows; the whole candidate card toggles selection; only the focused candidate expands its sentence choices; and the sticky confirm/cancel actions stay reachable and stack full-width at large font scales or narrow widths instead of collapsing.
- Settings is split into categories behind a sticky tab row, composes only the selected category, restores each category's scroll position, validates each field in place with keyboard navigation, and renders resource or setup failures on their originating card rather than a detached snackbar.
- The onboarding wizard uses an inset-safe scaffold with fixed navigation and a step indicator, treats system back as "previous step", labels required versus optional steps truthfully, orders AnkiDroid setup before large downloads, and presents note-type mapping as a compact summary.
- Results lead with outcome counts and fold details away, and mining progress derives its title from the current stage instead of always reading "Adding notes to Anki".

### Added

- A `.cbz` or `.zip` whose `.mokuro` sidecar is contained inside the archive can be mined directly as the reading source, without a separate image archive.
- Known-word management moved to a dedicated screen that stays lazy and responsive with large lists.
- Restrained fade-through motion on coarse phase and step changes, animated progress and selection, and TalkBack pane-title and selection-count announcements on state changes.

### Fixed

- Screens hold their layout at font scale 2.0 and on narrow (480 dp) widths: no clipped or character-wrapped labels, no controls squeezed off screen, and adaptive controls fall back from horizontal to stacked or radio layouts when space is tight.
- Long deck names and readiness/status text wrap or ellipsize instead of being clipped.
- Mining file selections survive rotation and process death, with SAF access revalidated on restore and grants reconciled rather than released at startup.
- Generic "stopped unexpectedly" failures now carry a PII-safe digest (exception class plus first in-app frame, never the message or file paths) so opaque failures name where they came from.
- The wizard "all set" screen no longer shows a duplicate recovery action, and a single error is no longer rendered twice as competing banners.

## [0.1.5] - 2026-07-23

### Added

- Known-word management now supports previewed imports, search, removal, export, confirmed reset, excluded Anki decks, and bundled proper-name wordset selection.
- Setup gains a deck step that discovers existing AnkiDroid decks and offers an explicit create-or-use "Anki Miner" choice, instead of assuming a deck name.
- The selected note type is classified as writable and dedup-safe, useful, or fully enriched, with a nonblocking quality warning and a summary of which Anki field each mapped value writes to.
- Mining progress names its source (video, subtitles, or document) and includes the file name when the metadata is trusted, and mining screen titles carry heading semantics for TalkBack.
- A run that queried the `localaudio` server ends with a privacy-safe expression-audio summary — counts of unavailable, timeout, policy-rejected, oversized, malformed, and non-audio results plus fallback-pack hits, never any URLs.

### Changed

- Settings reset is split into confirmed mining-default, Anki-target, and resource-choice scopes. Each scope preserves unrelated configuration, and malformed stored settings recover per key instead of clearing the whole store.
- AnkiConnect-Android `localaudio` remains the primary expression-audio source, ahead of imported-pack fallback. Loopback directory access, JSON size, source count, URL length, redirects, total attempts, and redirect destinations are now bounded and policy-checked. A rejected or failed query still falls through to imported packs, and no request is made when the expression-audio field is unmapped.
- The four bundled proper-name wordsets are enabled by default on fresh installs. A one-time settings migration preserves existing users' effective choices, so upgrading never silently changes filtering.
- Settings text and number fields coalesce edits with a short debounce instead of writing on every keystroke; toggles and reordering still save immediately, and pending edits flush when the app stops.
- The curation confirm/cancel row is a sticky bottom bar that respects the keyboard and navigation-bar insets, and the post-run result summary is length-bounded on both video and reading.

### Fixed

- Two Anki Miner fields can no longer be mapped to the same Anki field. Duplicate destinations are rejected in Settings, at verification, and at the engine boundary, instead of letting one value silently overwrite the word field.
- Re-selecting the same note type leaves the field mapping unchanged, and switching to a different note type keeps every still-valid mapping, auto-fills only the rest without collisions, and reports which mappings were discarded.
- Mokuro image archives with a `.cbz` extension can be selected again. Most Android file providers report them as `application/x-cbz`, which the picker did not accept.
- Status-bar and navigation-bar icons follow the app's theme rather than the system theme and re-apply on theme change, so bar icons stay visible when the two differ.
- Dictionary selector chips wrap onto multiple lines instead of being clipped on narrow screens or at large font scales.
- File selections on the mining screens survive rotation and process death, with access revalidated on restore, and system insets are owned by a single scaffold layer instead of being applied twice.
- A failure to persist wizard completion is now recoverable, with a visible error, a retry, and a clearly labelled continue-for-this-session escape; pending interrupted Anki work stays visible in recovery even when AnkiDroid is absent or unreadable.

## [0.1.4] - 2026-07-20

### Added

- AV1 video support. The bundled FFmpeg now includes the dav1d decoder, so screenshots extract from AV1 releases (mkv, webm, and mp4) instead of failing every word.
- The engine writes a capped log file, and Settings gains a separate "Share engine log" action so extraction failures can finally be reported with their actual FFmpeg errors. The log can include selected file names; review it before sending — the existing tester diagnostics report stays codes-and-counts only.

### Fixed

- **Media extraction no longer fails for every word.** Selected videos are now copied into app cache before FFmpeg runs. Android's scoped storage blocked FFmpeg child processes from reopening the picked file's descriptor (`Permission denied` on `/proc/self/fd/N`), which made every audio and screenshot extraction fail on every device since 0.1.0.
- Cancelling a run while the video is still being prepared now ends it as "Cancelled" instead of "Mining stopped".

## [0.1.3] - 2026-07-20

### Added

- Expression audio now pulls from the on-device AnkiConnect-Android `localaudio` server by default, with your imported local audio packs kept as an ordered fallback. A run with `localaudio` and no packs still records expression audio.

### Changed

- Settings save automatically as you edit, matching the desktop app. The hard-to-reach Save button is gone; Restore defaults and the incomplete-number warning stay.

### Fixed

- Media (audio and screenshots) is no longer dropped with "N media file(s) could not be stored in Anki." App-data paths are now canonicalized on both sides so every media source matches the approved staging root.
- A dictionary, frequency list, or audio resource installed while Settings has unsaved edits now appears in its priority list immediately instead of only after a restart.
- Only Word/Expression is a required Anki field again. Sentence, definition, picture, audio, and the furigana fields are no longer wrongly mandatory and no longer block mining setup.
- Large Yomitan dictionaries that previously failed as "oversized" now import, and imports that fail on an unsupported compression method report an actionable, method-named error instead of a generic "corrupt" message.
- Import, resource, Anki, and save failures now appear as a snackbar instead of a card that could land off-screen higher up the Settings scroll and be missed.

## [0.1.2] - 2026-07-19

### Changed

- Anki setup now uses your own note type. Connect AnkiDroid, pick any note type you already have, and map Anki Miner's fields onto it — the same detect-and-map approach as the desktop app. Anki Miner no longer creates or manages a note type of its own.

### Fixed

- The Anki note-type setup no longer strands you on a dead "Resume verified setup" button when AnkiDroid cannot be read. Setup now guides you to connect AnkiDroid first, then select and verify a note type, and mining reports a clear, actionable reason when a note type is not yet ready instead of doing nothing.

### Removed

- First-party "Anki Miner" note-type provisioning, verification, and recovery. If an earlier build already created that note type, just select it during setup — no cards are lost.

## [0.1.1] - 2026-07-19

First published release; supersedes the internal 0.1.0 test build.

### Added

- Light/Dark theme setting (dark by default) in Settings → UI.
- JMdict (English) as a second pinned dictionary download alongside Jitendex; either, both, or neither can be installed.
- Skippable onboarding wizard (tokenizer, dictionary choice, AnkiDroid) replacing the mandatory first-run Setup tab; re-runnable from Settings → UI.
- Launcher icon ported from the desktop Anki Miner logo, with a monochrome themed-icon variant.
- Third-party license notices are bundled in the APK and viewable from Settings → Licenses → third-party notices.

### Changed

- Bottom navigation mirrors the desktop app: exactly Video, Reading, and Settings tabs, text-only, always enabled; the app starts on Video.
- All setup and resource management relocated into Settings, organised in the desktop section order (Anki, Media, Dictionaries, Audio, Frequency, Filtering, UI). Mining tabs show an inline readiness notice pointing to Settings instead of being disabled.
- Option pickers use Material segmented buttons instead of check-prefixed buttons.

### Removed

- The Setup tab and forced first-run flow.
- The legacy "Lapis" note-type migration path.

### Initial alpha implementation

Historical state: note-model provisioning below was superseded by
[0.1.2](#012---2026-07-19), which requires a user-selected existing note type
and permits only target-deck creation. The local-pack-only expression-audio
design was superseded by [0.1.3](#013---2026-07-20); current safety bounds are
recorded under [0.1.5](#015---2026-07-23).

#### Capabilities

- Android application shell, first-run setup, persistent settings, local video/subtitle mining, and TXT/Aozora, subtitle, EPUB, and Mokuro reading mining with paged vocabulary curation.
- First-party Anki Miner note model provisioning, ContentProvider note/media export, durable mutation recovery, explicit remediation, and notification routing back to the active run.
- Private dictionary, frequency, pitch-accent, known-word, proper-name wordset, and expression-audio resources with import, validation, recovery, attribution, and configurable provider priority.
- Offline Japanese Android TTS sentence audio for reading cards, with no network-voice fallback.
- Post-curation media-processing foreground execution with progress, cancellation, timeout handling, and a policy evidence checklist.
- Pinned Chaquopy runtime, synchronized Python engine, external UniDic installation, native tokenizer and FFmpeg tooling, golden parity fixtures, and host/emulator acceptance harnesses.
- Durable, bounded SAF staging for seekable and non-seekable providers, reading archives, and media inputs.
- GPL-3.0-or-later licensing with a bundled third-party NOTICE and an in-app privacy summary.
- Desktop-derived reading parity for Aozora, subtitle, EPUB, and Mokuro input,
  including packaged Android replay of a real reading card.
- Resumable resource downloads across process death, setup readiness refresh,
  long-list curation virtualization, and privacy-safe tester diagnostics.

#### Security

- Resource downloads require HTTPS and immutable size/hash verification.
- Custom resource parsing, archive extraction, bridge messages, callbacks, and card HTML are bounded and fail closed; remote dictionary media URLs are not permitted in generated notes.
- Media probe cancellation kills and reaps ffprobe/ffmpeg children.
