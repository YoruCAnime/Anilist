# AniList EXP Bar

by **YoruC**

Turns your reading and watching into a grind: every chapter and episode gives EXP, you level up like a RuneScape
skill (level 99 = 13,034,431 EXP), and an EXP bar sits beside your own profile.

![AniList EXP Bar](preview.png)

- **EXP bar** in the empty margin beside your profile (left by default, the ⇄ button moves it to the right). It
  only shows on your own profile, stays in view while you scroll and keeps clear of everything else on the page
- **A random anime girl picture** at the top of the panel, a new one on every page load: taken from your own
  favourite characters when you have a few female ones, else from a built-in set (Tampermonkey's menu switches it off)
- **Live**: it reads your own list activity, so chapters and episodes count wherever you track them
  (AniList itself, a tracker, your phone). What you read while AniList was closed is counted the next time you open it
- **Skills with a total level**, like the OSRS skills tab: Reading, Watching and six genre skills (Romance, Comedy,
  Action, Fantasy, Drama, Slice of Life). A chapter or episode trains Reading / Watching and every genre the series
  has. A skill at 99 gives a **skill cape** ring round your level picture; all eight at 99 is the max cape.
- **EXP drops** per skill float up when EXP comes in, and a tracker line shows **EXP / hour** and the time to the
  next level.
- **Daily quests pay like a genie lamp**: the big one is your level x 10 (medium x 5, small x 2).
- **EXP grows with your level, like better training methods in OSRS**: a chapter is 25 EXP at level 1, about 100
  at level 50 and about 360 at level 99, while every level needs more than the one before, so each level takes
  longer (level 99 is roughly 50,000 chapters). The panel shows what a chapter / episode gives right now.
- Base numbers before that scale: **250 EXP per chapter, 800 per episode** (a 24-minute one; longer and shorter episodes scale), **2,000** for
  finishing a series. It is a slow grind on purpose
- **"Level 60 in about 34 chapters or 10 episodes"**: always shows how far the next level is
- **A funny anime-style line on every level-up**
- **77 picture badges** of anime characters: one every 10 levels, **Holo at level 99**, a new one every 10 levels
  after that (109, 119, ...), and challenge badges (50 chapters in a day, likes, night reading ...).
- **39 of them are special milestone badges**: hexagons with a bronze, silver, gold, diamond or prismatic ring for
  chapters read, episodes watched, daily quests done, manga finished, anime finished and streaks. Everything counts
  from the day you install it, never your old list.
  The newest level badge is the picture next to your level; **click any badge you own** to show that one instead
  (click it again for automatic). **All badges** opens the guide: every badge with its
  picture, what it needs (which level, how many quests, chapters ...) and how far you are
- **3 easy daily quests**, new every midnight: read or watch a few, like activities, look at anime or manga pages,
  try different series ... each pays a little bonus EXP, all three pay a bonus on top
- **Streak**: every day in a row with EXP adds +1 % EXP, up to +10 %
- **Drop curse**: dropping a series costs you 10 % of your EXP for the next 20 minutes
- After level 99 every level costs 400,000 EXP

![Special milestone badges](badges.png)

It finds your account by itself and starts at level 1 on the day you install it. Your progress is kept in
Tampermonkey's storage on your browser.

It uses two anime-style fonts from Google Fonts (Mochiy Pop One, Zen Maru Gothic).

It is light: nothing runs in background tabs, it asks AniList for your newest activity once a minute while an
AniList tab is in front, and the bar is only drawn on your own profile.

## Install

1. Install the **Tampermonkey** extension for your browser (Chrome, Brave, Edge or Firefox).
2. Open **[anilist-exp-bar.user.js](https://raw.githubusercontent.com/YoruCAnime/Anilist/refs/heads/main/exp-bar/anilist-exp-bar.user.js)**
   and click **Install** on Tampermonkey's page.
3. Reload your AniList tabs and open your profile.

Tampermonkey's menu has three switches: move the bar to the other side, background picture on / off, and
level-up notes on / off.

Badge pictures are small crops of the characters' AniList pictures; the characters belong to their creators.
