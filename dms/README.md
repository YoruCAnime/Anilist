# AniList DMs

by **YoruC**

Your private AniList message chats as DMs: a small chat button in the bottom-right corner of AniList.

- Newest messages at the bottom, last 10 shown, older ones with **Show older**
- Red number + a quiet "nya" when someone writes (sound and volume in ⋯, can be turned off). It plays in the tab you are using, even when the AniList tab is in the background. While you are in another tab or app (a video, a stream) a **Windows notification** shows who wrote (click it to open the chat; switch in ⋯)
- Live preview while you type, emojis, GIFs, pictures, videos, YouTube, spoilers - just like AniList
- **X / Twitter videos**: paste a post link (or type `webm(x.com/...)`) and it becomes the post's own video file, so it plays for everyone on AniList
- **GIF search built in**: the GIF button in the chat searches Tenor - no other script needed
- **Listen together**: search YouTube inside the chat, preview a video in a small floating player, then **Play for both** - your friend joins with one click and play / pause / jumping stay in step for both of you (needs live chat on)
- **Stickers**: Waguri (The Fragrant Flower Blooms with Dignity), Doro (NIKKE), Spice and Wolf (Holo), SNAFU, Yui (SNAFU), KonoSuba, Chuunibyou, Bunny Girl Senpai and Kaguya-sama tabs (892 stickers, no clip twice), each set starting with its greetings (Hi / Good morning / Good night / Bye), a **GIF** tab with every moving sticker, plus a search box for stickers and emojis ("waguri", "good night", "bye", "hug", "doro food", "gif")
- Every emoji and sticker tab sits in a column on the left of the emoji box, sticker sets first, so you see them all at once
- Click a picture or video to see it big
- Drag the top bar to move the chat, drag an edge to resize; click the top bar to hide it (the chat button brings it back)
- Text size in ⋯
- **Background** in ⋯: Default, Dark, Light, AniList (your site theme's colour) or **your own picture** (shown whole, with a Darken slider; it stays in your browser)
- New messages pop in, and a ↓ button jumps back to the newest message when you have scrolled up
- **Search** a chat: 🔍 in the top bar or Ctrl+F (Enter = older match, **Older** searches further back)
- **"… is typing"** in live chats (⚡), for both of you (switch in ⋯, on)
- **Pinned messages**: Pin on any message puts it in a bar at the top of the chat; click it to go there. In live chats you both see the same pins, elsewhere only you do (switch in ⋯, on)
- **Pin** chats to the top of the list (hover a chat, press 📌)
- **Chats added by themselves** (switches under ⋯): a private message to or from you (on), a mention of you (off), a public message on your profile or one you post on someone's (off). Only what comes after a switch is on; a chat you removed comes back only with a newer message
- **Your chat list stays** after logging out of AniList or a browser that wipes site data on close (a copy for your account is kept in Tampermonkey's own storage)
- **Quieter AniList notifications** (switch, on): chats in your list with more than 4 messages are left out of AniList's own notifications page; they still show in the chat
- **⚡ Live chat** in private chats: messages arrive instantly with no waiting between them, and once the chat has been quiet for 5 minutes they are copied into the AniList chat as one message (the plugin keeps showing them as normal bubbles). Press ⚡ in the chat's top bar; the other person's plugin turns on by itself. Live messages are scrambled with a key that only exists inside your private AniList chat, so the live chat server only ever sees scrambled text. You can edit or delete your own live messages (from the browser you sent them from). Both people need the plugin to chat live. Works in public message chats too: there the key goes to the other person as one private message (hidden by the plugin), never into the public chat.
- Pick your notification sound in ⋯: 4 built in (Nya, the old Nya, Anime cat girl, Nico Nico Nii), shared ones from [Yoru_dropbox](https://github.com/j35draaken-ui/Yoru_dropbox) (they appear by themselves), or **Add your own** (10 s and 2 MB at most; it stays in your browser)
- Like, reply, edit and delete messages
- **+** to add a chat (your message posts are listed, one click)
- Works on every AniList page, PC and phone

## Install

**PC**

1. Get **Tampermonkey** for your browser
   ([Chrome / Brave](https://chromewebstore.google.com/detail/tampermonkey/dhdgffkkebhmkfjojejmpbldmpobfkfo) ·
   [Edge](https://microsoftedge.microsoft.com/addons/detail/tampermonkey/iikmkjmpaadaobahmlepeloendndfphd) ·
   [Firefox](https://addons.mozilla.org/firefox/addon/tampermonkey/)).
   Chrome / Brave / Edge: switch on **Developer mode** on the extensions page.
2. Click **[Install AniList DMs](https://raw.githubusercontent.com/YoruCAnime/Anilist/refs/heads/main/dms/anilist-dms.user.js)** and press **Install**.
3. Reload AniList.

**Phone (Android)**

1. Get **[Firefox](https://play.google.com/store/apps/details?id=org.mozilla.firefox)** and add
   **[Tampermonkey](https://addons.mozilla.org/android/addon/tampermonkey/)** from its add-ons.
2. Open the **[install link](https://raw.githubusercontent.com/YoruCAnime/Anilist/refs/heads/main/dms/anilist-dms.user.js)** in Firefox and tap **Install**.

Updates: a green ⬆ shows on the chat button and in the chat's top bar when there is a new version. Click it and press **Update**. You can also ask any time: ⋯ > **Check for updates**.
