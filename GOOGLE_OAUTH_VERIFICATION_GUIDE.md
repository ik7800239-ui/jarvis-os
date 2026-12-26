# Google OAuth App Verification Guide — JarvisOS & JARVIS AI

Is guide ka purpose Google sign-in mein doosre Gmail accounts par dikhne wali **"Google hasn't verified this app / Back to safety -> Advanced (unsafe)"** warning ko permanently hatana hai.

---

## Kyun Aati Hai Yeh Screen (Quick Summary)
- **Developer account (`ik7800239@gmail.com`)** ko Google project owner maanta hai, isliye woh seedha sign in ho jaata hai.
- Jab koi **doosra Gmail account** sign in karta hai, toh **usi doosre user ka khud ka YouTube channel / Gmail** connect hota hai (developer account par upload nahi jaata). Google bas user ko warning dikhata hai kyunki Client ID `749411115243-87qnnv7pmknvdblomjq06otbam91ui9s.apps.googleusercontent.com` abhi **Google OAuth Verified** nahi hai aur **`youtube.upload`** / **`drive.readonly`** jaise **Sensitive scopes** maangta hai.
- **Naye Code Update (JarvisOS v8.1.0 & JARVIS AI v6.9.5) mein humne yeh clean kar diya hai:**
  1. **Basic Sign-In** (`openid`, `userinfo.email`, `userinfo.profile`) ab **`youtube.upload` se alag** hai — jab Google Cloud project **In Production** ho, toh normal Sign-In aur Stitch MCP par koi "unsafe" screen nahi aayegi.
  2. Unused **Restricted Gmail/Calendar scopes** (`gmail.readonly`, `gmail.send`, `calendar` jo paid annual CASA security audit maangte the) code se hata diye gaye hain — isse Google OAuth Verification **100% free** (sirf consent review + demo video, bina paid audit ke) ho sakti hai!

---

## Step-by-Step Google Cloud Console Setup

1. **Google Cloud Console kholo:**
   - URL: `https://console.cloud.google.com/`
   - Apne owner account (`ik7800239@gmail.com`) se login karo aur woh project select karo jisme Client ID `749411115243-87qnnv7pmknvdblomjq06otbam91ui9s.apps.googleusercontent.com` bana hai.

2. **Audience / Publishing Status check karo:**
   - Left menu -> **Google Auth Platform** (ya **APIs & Services -> OAuth consent screen**) -> **Audience**.
   - **External** selected hona chahiye.
   - Agar sirf apne kuch accounts (100 limit) chalane hain toh **Test users** mein emails add kar sakte ho, lekin **sabhi users ke liye bina warning** chahiye toh **Publish App -> In Production** par click karo.

3. **Branding & Authorized Domains bhara hua rakhna:**
   - **App name:** `JARVIS AI & JarvisOS` (avoid adding unrelated Google/YouTube brand names inside the app name itself)
   - **User support email:** `ik7800239@gmail.com`
   - **Application home page:** `https://ik7800239-ui.github.io/Jarvis-app/`
   - **Application privacy policy link:** `https://ik7800239-ui.github.io/Jarvis-app/privacy.html` *(updated with Google Limited Use Policy)*
   - **Application terms of service link:** `https://ik7800239-ui.github.io/Jarvis-app/terms.html`
   - **Authorized domains:** `github.io`
   - **Developer contact email:** `ik7800239@gmail.com`

4. **Data Access / Scopes (Sirf yahi exact scopes rakho):**
   - Non-sensitive:
     - `openid`
     - `https://www.googleapis.com/auth/userinfo.email`
     - `https://www.googleapis.com/auth/userinfo.profile`
   - Sensitive (inhe hi declare karo — **Gmail ya Calendar add mat karna**):
     - `https://www.googleapis.com/auth/youtube.upload` — *"Users create AI Reels/Shorts inside JARVIS AI / JarvisOS and tap Publish / Schedule to upload those user-owned MP4 videos directly to their own YouTube channel."*
     - `https://www.googleapis.com/auth/youtube.readonly` — *"Displays the user's connected YouTube channel name cleanly in Social Studio."*
     - `https://www.googleapis.com/auth/drive.readonly` — *"Optional read-only Google Drive MCP access when requested by user inside the coding IDE."*
     - `https://www.googleapis.com/auth/webmasters.readonly` & `https://www.googleapis.com/auth/analytics.readonly` — *"Optional read-only Google Search Console sitemap and traffic checks triggered by the user."*

5. **Unlisted YouTube Demo Video Script (60–90 seconds screen recording):**
   - Google Verification team video mein yeh cheezein saaf dekhna chahti hai:
     1. App open karke **Social Studio / Settings** mein **Sign In YouTube** tap karo.
     2. Chrome OAuth consent screen par **URL bar zoom/clear dikhao** (jisme `client_id=749411115243-...` aur requested scopes dikhein) aur login + **Allow** tap karo *(agar unverified screen aaye toh review demo ke liye Advanced -> Continue dikha kar grant karo)*.
     3. Waapas app mein aa kar dikhao ki aapka channel connect ho gaya aur ek sample short video **YouTube par Upload** ho raha hai + **Search Console/Drive MCP** kaise user trigger par read karta hai.
   - Video ko YouTube par **Unlisted** upload karke **Verification Center** form mein link paste karo.

6. **Submit for Verification:**
   - **Google Auth Platform -> Verification Center -> Prepare for verification** -> Scope justifications + YouTube demo link submit karo.
   - Brand + Sensitive scope review approve hote hi **"Google hasn't verified this app / Back to safety"** har naye Gmail account se hamesha ke liye hat jayega!

> **Important Note on YouTube Public vs Private Uploads:** OAuth App Verification ke alawa, YouTube Data API ke default quota rules ke hisaab se newly created unverified **YouTube API Compliance** projects par uploaded videos private hold par ja sakte hain jab tak YouTube API Audit form (`support.google.com/youtube/contact/yt_api_form`) complete na ho. App ke Social Studio mein `privacyStatus` setting aapke YouTube API project ki compliance status follow karti hai.
