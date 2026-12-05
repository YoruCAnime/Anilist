# AniList Send Queue

by **YoruC**

AniList only allows so many requests a minute. Go over it (easy with a few plugins running) and your reply is
refused with "Too Many Requests" / "slow down", and you have to press Publish again later.

With this userscript the post is not refused: it **waits in a queue and is posted by itself** the moment AniList allows it.

![A reply waiting above the comment box, with a countdown](waiting-reply.png)

- For what you write in **AniList's own comment boxes**: **replies** to activities, **status posts**, **messages** on profiles and **forum comments**, anywhere on
  AniList: Global, Following, your own activities, other people's, a single activity page
- The waiting reply is shown **right above the box you wrote it in**, with a countdown, so you see where it will appear.
  No extra buttons or boxes on the page
- Write more while you wait: they are posted in order
- When it is posted, AniList shows it like any normal reply
- **Cancel** a waiting post, or **Try now**
- Close or reload the page while something waits: it is kept and posted from your next AniList page.
  Only if a post could not be sent, or the page closed in the very moment of sending, a small box bottom left
  asks what to do (send it, copy the text, discard), so nothing is lost or posted twice
- Nothing shows while AniList is not asking you to slow down

> It can't make AniList's limit go away: other people only see your reply once AniList has taken it. The wait is
> usually under a minute. (The instant ⚡ live chat is part of [AniList DMs](../dms) and only works in private chats,
> because both people run the plugin there.)

## Install

**PC**

1. Get **Tampermonkey** for your browser
   ([Chrome / Brave](https://chromewebstore.google.com/detail/tampermonkey/dhdgffkkebhmkfjojejmpbldmpobfkfo) ·
   [Edge](https://microsoftedge.microsoft.com/addons/detail/tampermonkey/iikmkjmpaadaobahmlepeloendndfphd) ·
   [Firefox](https://addons.mozilla.org/firefox/addon/tampermonkey/)).
   Chrome / Brave / Edge: switch on **Developer mode** on the extensions page.
2. Click **[Install AniList Send Queue](https://raw.githubusercontent.com/YoruCAnime/Anilist/refs/heads/main/send-queue/anilist-send-queue.user.js)** and press **Install**.
3. Reload your AniList tabs.

**Phone (Android)**

1. Get **[Firefox](https://play.google.com/store/apps/details?id=org.mozilla.firefox)** and add
   **[Tampermonkey](https://addons.mozilla.org/android/addon/tampermonkey/)** from its add-ons.
2. Open the **[install link](https://raw.githubusercontent.com/YoruCAnime/Anilist/refs/heads/main/send-queue/anilist-send-queue.user.js)** in Firefox and tap **Install**.

To update later: open the same link again and click **Update**.

## Light, private, and it leaves other plugins alone

- It only runs on anilist.co. Other sites never see it.
- While AniList is not asking you to slow down it does nothing: no timers, nothing added to the page, nothing stored.
- It does not touch what other AniList scripts send (DMs, Chat View, the App and so on). They keep working exactly
  as before, with their own waiting.
- It only talks to anilist.co. No server, no account, no key.
- Waiting posts are kept in your browser only, and removed once they are posted.
- One tiny extra request per slow down, to learn how long AniList wants you to wait. Nothing else.

## License

MIT, see [LICENSE](LICENSE).
