package com.israil.jarvisos.media;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

public class StoryScript {

    public static final int THEME_CARTOON = 0;
    public static final int THEME_CYBER = 1;
    public static final int THEME_COSMIC = 2;
    public static final int THEME_KINETIC = 3;
    public static final int THEME_3D_POLY = 4;
    public static final int THEME_3D_CITY = 5;

    public static final String[] THEME_NAMES = {
        "🎭 Toon Depth 3D",
        "⚡ Neon Cyber 3D",
        "🚀 Cosmic Warp 3D",
        "✨ Flow Kinetic 3D",
        "🧊 HoloForge 3D Prism",
        "🌆 Cyber Skyline 3D"
    };

    public static final String[] BGM_NAMES = {
        "🔇 Silent Voice Only",
        "🎧 Chill Lo-Fi Synth",
        "🔥 Upbeat Creator Pop",
        "🌌 Cinematic Ambient"
    };

    public static final int FORMAT_STORY = 0;
    public static final int FORMAT_FACTS = 1;
    public static final int FORMAT_QUOTES = 2;
    public static final int FORMAT_TECH = 3;
    public static final int FORMAT_PODCAST = 4;
    public static final int FORMAT_NEWS = 5;

    public static final String[] FORMAT_NAMES = {
        "🎬 Cinema Story",
        "🧠 Top-4 Facts",
        "✍️ Quotes & Mindset",
        "📈 Tech & Growth",
        "🎙️ Podcast Clip",
        "📰 Breaking Alert"
    };

    public static final int[] DURATION_OPTIONS = {10, 16, 24, 30, 45, 60};

    public static class Scene {
        public String badge;
        public String narration;
        public String subtitle;
        public String visualPrompt = "";
        public String recipe = "";
        public float durationWeight = 1.0f;
        public int mood;

        public Scene(String badge, String narration, String subtitle, int mood) {
            this(badge, narration, subtitle, "", mood, 1.0f, "");
        }

        public Scene(String badge, String narration, String subtitle, String visualPrompt, int mood) {
            this(badge, narration, subtitle, visualPrompt, mood, 1.0f, "");
        }

        public Scene(String badge, String narration, String subtitle, String visualPrompt, int mood, float durationWeight) {
            this(badge, narration, subtitle, visualPrompt, mood, durationWeight, "");
        }

        public Scene(String badge, String narration, String subtitle, String visualPrompt, int mood, float durationWeight, String recipe) {
            this.badge = badge;
            this.narration = narration;
            this.subtitle = subtitle;
            this.visualPrompt = visualPrompt == null ? "" : visualPrompt;
            this.mood = mood;
            this.durationWeight = durationWeight > 0.05f ? durationWeight : 1.0f;
            this.recipe = recipe == null ? "" : recipe.trim();
        }
    }

    public String title;
    public String language;
    public int theme;
    public int contentFormat = 0;
    public int aspectMode;
    public int bgmMood;
    public int durationSec = 16;
    public String customHtml = "";
    public VideoStyleCloner.StyleBlueprint blueprint;
    public List<Scene> scenes = new ArrayList<>();

    public String fullCaption() {
        StringBuilder sb = new StringBuilder(title);
        sb.append("\n\n");
        for (Scene s : scenes) {
            sb.append("• ").append(s.subtitle).append("\n");
        }
        sb.append("\n#JarvisOS #AI #Reels #Shorts");
        return sb.toString();
    }

    public String toJson() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("title", title);
            obj.put("contentFormat", contentFormat);
            JSONArray arr = new JSONArray();
            for (Scene sc : scenes) {
                arr.put(new JSONObject()
                    .put("badge", sc.badge)
                    .put("narration", sc.narration)
                    .put("subtitle", sc.subtitle)
                    .put("duration_weight", sc.durationWeight)
                    .put("recipe", sc.recipe == null ? "" : sc.recipe)
                    .put("visual", sc.visualPrompt == null ? "" : sc.visualPrompt));
            }
            obj.put("scenes", arr);
            return obj.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public static StoryScript fromSavedOrBank(MediaPrefsAdapter prefs) {
        String raw = prefs.getCustomScriptJson();
        if (!raw.isEmpty()) {
            try {
                StoryScript s = parseJson(raw, prefs);
                if (s != null) return s;
            } catch (Exception ignored) {}
        }
        return fromBank(prefs.getEpisodeIndex(), prefs.getLang(), prefs.getTheme(),
            prefs.getAspect(), prefs.getBgm(), prefs.getDurationSec(), prefs.getContentFormat());
    }

    public static StoryScript parseJson(String json, MediaPrefsAdapter prefs) throws Exception {
        JSONObject parsed = new JSONObject(json);
        StoryScript script = new StoryScript();
        script.title = parsed.optString("title", "JarvisOS Media Visual");
        script.language = prefs.getLang();
        script.theme = prefs.getTheme();
        script.contentFormat = parsed.optInt("contentFormat", prefs.getContentFormat());
        script.aspectMode = prefs.getAspect();
        script.bgmMood = prefs.getBgm();
        script.durationSec = prefs.getDurationSec();
        JSONArray arr = parsed.getJSONArray("scenes");
        for (int i = 0; i < Math.min(12, arr.length()); i++) {
            JSONObject sc = arr.getJSONObject(i);
            String narr = sc.getString("narration");
            float dw = (float) sc.optDouble("duration_weight", 1.0);
            script.scenes.add(new Scene(
                sc.optString("badge", i == 0 ? "INTRO" : String.format(java.util.Locale.US, "STEP %02d", i + 1)),
                narr,
                sc.optString("subtitle", narr),
                sc.optString("visual", ""),
                i,
                dw,
                sc.optString("recipe", "")
            ));
        }
        return script.scenes.isEmpty() ? null : script;
    }

    public static StoryScript fromBank(int index, String lang, int theme, int aspect, int bgm, int durationSec) {
        return fromBank(index, lang, theme, aspect, bgm, durationSec, 0);
    }

    public static StoryScript fromBank(int index, String lang, int theme, int aspect, int bgm, int durationSec, int format) {
        boolean hi = !"en".equalsIgnoreCase(lang);
        StoryScript s = new StoryScript();
        s.language = hi ? "hi" : "en";
        s.theme = theme;
        s.contentFormat = format;
        s.aspectMode = aspect;
        s.bgmMood = bgm;
        s.durationSec = Math.max(8, Math.min(60, durationSec));

        if (format > 0) {
            return buildVersatileOffline(s, format, hi, index, "");
        }
        String[][][] bank = hi ? HI_BANK : EN_BANK;
        String[][] ep = bank[Math.abs(index) % bank.length];
        s.title = ep[0][0];
        for (int i = 1; i < ep.length; i++) {
            s.scenes.add(new Scene(ep[i][0], ep[i][1], ep[i][2], i - 1));
        }
        return s;
    }

    public static StoryScript generateForContentFormat(MediaPrefsAdapter prefs, int format, String topic) {
        prefs.setContentFormat(format);
        String cleanTopic = topic == null ? "" : topic.trim();
        String fmtHint;
        switch (format) {
            case FORMAT_FACTS: fmtHint = "Top 4 surprising Facts / Countdown (#4, #3, #2, #1)"; break;
            case FORMAT_QUOTES: fmtHint = "4 deep poetic Shayari / viral Mindset Quote stanzas"; break;
            case FORMAT_TECH: fmtHint = "4 crisp Tech / Finance / Growth metric insights"; break;
            case FORMAT_PODCAST: fmtHint = "4 engaging Host vs Guest Podcast Q&A highlight lines"; break;
            case FORMAT_NEWS: fmtHint = "4 breaking news / viral update bullet alerts"; break;
            default: fmtHint = "4-scene animated visual story"; break;
        }
        if (AiProviderClient.hasAnyRemoteProvider(prefs)) {
            String fullPrompt = fmtHint + (cleanTopic.isEmpty() ? "" : (" specifically about: " + cleanTopic));
            StoryScript ai = generateWithGeminiTopic(prefs, fullPrompt, prefs.getTheme());
            if (ai != null) {
                ai.contentFormat = format;
                prefs.setCustomScriptJson(ai.toJson());
                return ai;
            }
        }
        StoryScript s = new StoryScript();
        s.language = prefs.getLang();
        s.theme = prefs.getTheme();
        s.contentFormat = format;
        s.aspectMode = prefs.getAspect();
        s.bgmMood = prefs.getBgm();
        s.durationSec = prefs.getDurationSec();
        buildVersatileOffline(s, format, !"en".equalsIgnoreCase(prefs.getLang()), prefs.nextEpisodeIndex(4), cleanTopic);
        prefs.setCustomScriptJson(s.toJson());
        return s;
    }

    private static StoryScript buildVersatileOffline(StoryScript s, int format, boolean hi, int idx, String customTopic) {
        String tp = customTopic.isEmpty() ? (hi ? "स्मार्ट क्रिएशन" : "Smart Creation") : customTopic;
        s.scenes.clear();
        switch (format) {
            case FORMAT_FACTS:
                s.title = hi ? (tp + " — 4 अनसुने फैक्ट्स") : ("4 Mind-Blowing Facts: " + tp);
                if (hi) {
                    s.scenes.add(new Scene("फैक्ट #4", tp + " से जुड़ा यह पहला तथ्य ज़्यादातर लोगों को पता नहीं होता।", "क्या आप जानते थे? #4", 0));
                    s.scenes.add(new Scene("फैक्ट #3", "सही तकनीक और डेटा से नतीजे तीन गुना तेज़ हो जाते हैं।", "3x तेज़ नतीजे • #3", 1));
                    s.scenes.add(new Scene("फैक्ट #2", "दुनिया के टॉप क्रिएटर्स इसी सीक्रेट पैटर्न को रोज़ फॉलो करते हैं।", "प्रो सीक्रेट नियम • #2", 2));
                    s.scenes.add(new Scene("फैक्ट #1", "नंबर एक पर आता है आपका फोकस—अभी सेव और शेयर करें!", "नंबर 1 सच • अभी सेव करें!", 3));
                } else {
                    s.scenes.add(new Scene("FACT #4", "Most people miss this surprising detail about " + tp + ".", "Secret Fact #4", 0));
                    s.scenes.add(new Scene("FACT #3", "Smart automation cuts manual effort by over seventy percent.", "70% Less Effort #3", 1));
                    s.scenes.add(new Scene("FACT #2", "Top creators combine strong visuals with clear thirty-second hooks.", "Hook Formula #2", 2));
                    s.scenes.add(new Scene("FACT #1", "Consistency beats talent every single day. Follow for more!", "#1 Golden Rule!", 3));
                }
                break;
            case FORMAT_QUOTES:
                s.title = hi ? ("गहरी बात — " + tp) : ("Mindset Quote: " + tp);
                if (hi) {
                    s.scenes.add(new Scene("ख्याल 1", "वक़्त सबका बदलता है, बस हौसला ख़ामोशी से काम करते रहने का रखो।", "\"ख़ामोशी से मेहनत करो\"", 0));
                    s.scenes.add(new Scene("ख्याल 2", "भीड़ से अलग चलना मुश्किल ज़रूर है, पर मंज़िल सबसे ख़ास वहीं मिलती है।", "\"रास्ता खुद बनाओ\"", 1));
                    s.scenes.add(new Scene("ख्याल 3", "जिस दिन खुद पर यक़ीन पक्का हो गया, हर नामुमकिन आसान लगेगा।", "\"खुद पर यक़ीन\"", 2));
                    s.scenes.add(new Scene("अंतिम शब्द", "यह लाइन पसंद आई हो तो सेव करके दोस्तों को भेजें।", "सेव और शेयर करें ✨", 3));
                } else {
                    s.scenes.add(new Scene("LINE 1", "Work silently when the world doubts, let your output roar.", "\"Work In Silence\"", 0));
                    s.scenes.add(new Scene("LINE 2", "Discipline will carry you past every obstacle motivation cannot.", "\"Discipline Wins\"", 1));
                    s.scenes.add(new Scene("LINE 3", "Build your vision brick by brick, day by day.", "\"One Brick Daily\"", 2));
                    s.scenes.add(new Scene("SHARE", "Save this mindset and share it with someone building today.", "Save & Share ✨", 3));
                }
                break;
            case FORMAT_TECH:
                s.title = hi ? (tp + " टेक & ग्रोथ चार्ट") : (tp + " Tech & Data Breakdown");
                if (hi) {
                    s.scenes.add(new Scene("डेटा 2026", tp + " की ग्रोथ पिछले साल से तेज़ी से ऊपर जा रही है।", "ग्रोथ +140% ↑", 0));
                    s.scenes.add(new Scene("स्पीड", "ऑटोमेटेड सिस्टम में समय घटकर आधा और आउटपुट दोगुना होता है।", "2x स्पीड • कम मेहनत", 1));
                    s.scenes.add(new Scene("स्ट्रैटेजी", "तीन स्टेप्स अपनाएँ: रिसर्च, शॉर्ट वीडियो रेंडर और डेली ऑटो-अपलोड।", "3-स्टेप फॉर्मूला", 2));
                    s.scenes.add(new Scene("निष्कर्ष", "इस टेक गाइड को सेव करें और चैनल को फॉलो करें।", "सेव करें और आगे बढ़ें", 3));
                } else {
                    s.scenes.add(new Scene("METRICS", tp + " adoption is accelerating faster than last year.", "Growth +140% ↑", 0));
                    s.scenes.add(new Scene("EFFICIENCY", "Smart workflows cut delivery time in half cleanly.", "2x Speed Engine", 1));
                    s.scenes.add(new Scene("STACK", "Research trends, render visually, and publish on schedule.", "Automated Stack", 2));
                    s.scenes.add(new Scene("WRAP UP", "Bookmark this breakdown and subscribe for daily tech insights.", "Bookmark & Subscribe", 3));
                }
                break;
            case FORMAT_PODCAST:
                s.title = hi ? ("पॉडकास्ट: " + tp) : ("Podcast Clip: " + tp);
                if (hi) {
                    s.scenes.add(new Scene("HOST सवाल", "लोग पूछते हैं कि " + tp + " में असली शुरुआत कहाँ से करें?", "सवाल: शुरुआत कैसे करें?", 0));
                    s.scenes.add(new Scene("GUEST जवाब", "पहला नियम है इंतज़ार मत करो, जो टूल्स हाथ में हैं उन्हीं से शुरू करो।", "जवाब: आज ही शुरू करें", 1));
                    s.scenes.add(new Scene("DEEP POINT", "हर बड़े क्रिएटर के पहले दस प्रोजेक्ट साधारण थे, पर लगातार थे।", "लगातार अभ्यास ही कुंजी", 2));
                    s.scenes.add(new Scene("CLIP END", "ऐसी और पॉडकास्ट क्लिप्स के लिए अभी फॉलो बटन दबाएँ!", "फॉलो करना न भूलें 🎙️", 3));
                } else {
                    s.scenes.add(new Scene("HOST ASKS", "How does someone actually win at " + tp + " right now?", "Host: Where to start?", 0));
                    s.scenes.add(new Scene("GUEST REPLY", "Stop waiting for perfection—ship daily and refine with feedback.", "Guest: Ship Daily", 1));
                    s.scenes.add(new Scene("INSIGHT", "Every massive channel started with small imperfect experiments.", "Speed + Feedback", 2));
                    s.scenes.add(new Scene("OUTRO", "Follow for daily creator podcast highlights.", "Follow For Part 2 🎙️", 3));
                }
                break;
            default:
                s.title = hi ? ("ब्रेकिंग अपडेट: " + tp) : ("Breaking Trend: " + tp);
                if (hi) {
                    s.scenes.add(new Scene("लाइव अलर्ट", "अभी बड़ी अपडेट सामने आई है: " + tp + " चर्चा में सबसे ऊपर है।", "LIVE: " + tp, 0));
                    s.scenes.add(new Scene("मुख्य कारण", "पिछले कुछ घंटों में इस पर लाखों लोगों का ध्यान गया है।", "तेज़ी से वायरल अपडेट", 1));
                    s.scenes.add(new Scene("आप क्या करें", "ताज़ा जानकारी के साथ समय पर सही कंटेंट शेयर करना सबसे फायदेमंद है।", "सही वक़्त पर एक्शन", 2));
                    s.scenes.add(new Scene("अपडेट रहें", "हर ताज़ा ख़बर और ट्रेंड के लिए चैनल से जुड़े रहें!", "LIVE जुड़े रहें 📰", 3));
                } else {
                    s.scenes.add(new Scene("BREAKING", "Massive spotlight right now on " + tp + ".", "LIVE: " + tp, 0));
                    s.scenes.add(new Scene("WHAT HAPPENED", "Search interest spiked sharply in the last few hours.", "Rapid Surge", 1));
                    s.scenes.add(new Scene("NEXT STEP", "Early movers capture the highest organic reach today.", "Move Fast Today", 2));
                    s.scenes.add(new Scene("SUBSCRIBE", "Follow now for instant daily trend alerts!", "Stay Updated 📰", 3));
                }
                break;
        }
        return s;
    }

    public static StoryScript generateWithGeminiOrFallback(MediaPrefsAdapter prefs, int fallbackIdx) {
        if (AiProviderClient.hasAnyRemoteProvider(prefs)) {
            StoryScript ai = generateWithGeminiTopic(prefs, "inspiring tech, viral life lesson, or futuristic 3D mini story", prefs.getTheme());
            if (ai != null) return ai;
        }
        return fromBank(fallbackIdx, prefs.getLang(), prefs.getTheme(), prefs.getAspect(), prefs.getBgm(), prefs.getDurationSec());
    }

    public static StoryScript generateWithGeminiTopic(MediaPrefsAdapter prefs, String topic, int theme) {
        try {
            String langName = "en".equals(prefs.getLang()) ? "English" : "Hindi / natural Hinglish (spoken cleanly, Devanagari or crisp Roman Hindi)";
            int wordsPerScene = Math.max(8, Math.min(18, prefs.getDurationSec() / 3));
            String prompt = "You are a top viral Shorts/Reels director and ad film editor. "
                + "Write a completely original, high-retention 6-scene fast-cut motion-graphics reel script in " + langName
                + " (~" + prefs.getDurationSec() + " seconds total, ~" + wordsPerScene + " words per scene) specifically tailored to:\n" + topic
                + "\nCRITICAL VARIETY & FLOW RULE: Narrations across scenes 1..6 must read like ONE smooth continuous voiceover (no awkward robotic resets or long stops). "
                + "Give every video a fresh distinct per-scene 'recipe' mix (NEVER use the same template sequence twice). "
                + "Pick each scene's recipe dynamically from: kinetic_hook_split, phone_hud_orb, dot_matrix_100, progress_ring, node_network, growth_bar_chart, social_follow_cta, warning_hazard, documentary_cut, bento_stagger, metric_counter, terminal_code, hero_spotlight, finale_group. "
                + "Return STRICT JSON only: "
                + "{\"title\":\"short catchy title\",\"scenes\":[{\"badge\":\"HOOK\",\"recipe\":\"phone_hud_orb\",\"duration_weight\":1.0,\"narration\":\"smooth continuous spoken line\",\"subtitle\":\"bold 3-4 word hook\",\"visual\":\"detailed English motion-graphic or photoreal prompt, zero text\"}]} "
                + "with 6 fast brisk scenes. NEVER output generic filler.";

            String raw = AiProviderClient.generateTextSimple(prefs, prompt, 24000);
            if (raw != null && !raw.trim().isEmpty()) {
                String clean = raw.replace("```json", "").replace("```", "").trim();
                int sIdx = clean.indexOf('{');
                int eIdx = clean.lastIndexOf('}');
                if (sIdx >= 0 && eIdx > sIdx) clean = clean.substring(sIdx, eIdx + 1);
                StoryScript script = parseJson(clean, prefs);
                if (script != null && script.scenes.size() >= 4) {
                    script.theme = theme <= 0 ? THEME_3D_CITY : theme;
                    prefs.setCustomScriptJson(script.toJson());
                    prefs.addLog("AI (" + prefs.getActiveAiProvider() + ") ने नई स्क्रिप्ट बनाई: " + script.title);
                    return script;
                }
            }
        } catch (Exception e) {
            prefs.addLog("AI स्क्रिप्ट फॉलबैक: " + e.getMessage());
        }
        return null;
    }

    public static int bankCount() {
        return HI_BANK.length;
    }

    private static final String[][][] HI_BANK = {
        {
            {"छोटा कदम, बड़ी उड़ान"},
            {"शुरुआत", "सपने बड़े हों तो पहला छोटा कदम भी इतिहास रच सकता है।", "पहला कदम ही असली जीत है"},
            {"चुनौती", "रास्ते में कई मुश्किलें आईं, पर आरव ने हर दिन थोड़ा नया सीखा।", "हर दिन सिर्फ़ 1% सुधार"},
            {"बदलाव", "मेहनत और लगन ने धीरे-धीरे उसकी छोटी कोशिश को बड़ी ताकत बना दिया।", "लगातार प्रयास = जादू"},
            {"संदेश", "आज ही शुरू करें, क्योंकि कल कभी खुद चलकर नहीं आता।", "रोज़ नया कुछ रचें!"}
        },
        {
            {"कोड का जादू और भविष्य"},
            {"अनोखा कोड", "सिर्फ़ कुछ लाइनों का कोड पूरी दुनिया की तस्वीर बदल सकता है।", "कोड = आधुनिक जादू"},
            {"सफ़र", "हर ऐप और एनिमेशन एक छोटे से आइडिया से ही जन्म लेता है।", "आइडिया से रियलिटी तक"},
            {"चमत्कार", "जब क्रिएटिविटी और लॉजिक मिलते हैं, तो नामुमकिन भी आसान दिखता है।", "लॉजिक + क्रिएटिविटी"},
            {"निष्कर्ष", "सीखते रहो और बनाते रहो, अगला बड़ा क्रिएटर तुम ही हो।", "सब्सक्राइब और फॉलो करें!"}
        },
        {
            {"सन्नाटे में छुपी रोशनी"},
            {"रात्रि आकाश", "गहरी रात ही हमें बताती है कि छोटे तारे भी कितना चमक सकते हैं।", "अंधेरे में चमकते तारे"},
            {"खोज", "यात्री ने हार मानने के बजाय अपने अंदर की हिम्मत को जगाया।", "अंदर की हिम्मत सबसे बड़ी"},
            {"शिखर", "सही दिशा और धैर्य हो, तो सबसे ऊँचा पहाड़ भी झुक जाता है।", "धैर्य + दिशा = मंज़िल"},
            {"प्रेरणा", "खुद पर भरोसा रखो, तुम्हारी कहानी अभी शुरू ही हुई है।", "अपनी कहानी खुद लिखो"}
        },
        {
            {"रोबोट जिसने मुस्कुराना सीखा"},
            {"पहला दिन", "बिट्टू नाम का छोटा बॉट केवल नंबर गिनता था, पर दिल से खाली था।", "सिर्फ़ कोड, कोई भाव नहीं"},
            {"अहसास", "एक दिन उसने बारिश की बूँदों और बच्चों की हँसी को ध्यान से देखा।", "छोटी खुशियों की पहचान"},
            {"उड़ान", "तब उसे समझ आया कि असली स्मार्टनेस दूसरों की मदद करने में है।", "मदद ही असली ताक़त"},
            {"सीख", "तकनीक तभी सुंदर बनती है जब उसमें इंसानियत की मुस्कान जुड़े।", "शेयर और सपोर्ट करें!"}
        },
        {
            {"समय का सबसे कीमती नियम"},
            {"सुबह", "हर सुबह आपको चौबीस नए घंटे बिल्कुल मुफ़्त मिलते हैं।", "रोज़ 24 नए घंटे"},
            {"फोकस", "फालतू शोर से दूर रहकर सिर्फ़ एक बड़े लक्ष्य पर ध्यान लगाएँ।", "1 लक्ष्य पर 100% फोकस"},
            {"रफ़्तार", "सही सिस्टम बना लेने से आपका काम सोते हुए भी आगे बढ़ता है।", "स्मार्ट सिस्टम बनाओ"},
            {"आखिरी बात", "आज की मेहनत आपके आने वाले कल की आज़ादी तय करती है।", "बने रहें अगली रील के लिए!"}
        },
        {
            {"तारों के पार एक सफ़र"},
            {"लॉन्च", "तीन, दो, एक, और हमारा नन्हा अंतरिक्ष यान आसमान चीरकर निकल पड़ा।", "मिशन स्पेस लॉन्च!"},
            {"अंतरिक्ष", "नीले ग्रह से दूर, अनंत ब्रह्मांड में अनगिनत रहस्य चमक रहे थे।", "अनंत तारों की दुनिया"},
            {"खोज", "हर नए ग्रह ने सिखाया कि जिज्ञासा ही इंसान की सबसे बड़ी शक्ति है।", "जिज्ञासा से खुलते रास्ते"},
            {"वापसी", "सपने हमेशा आसमान से भी ऊँचे देखो, रास्ता खुद बन जाएगा।", "फॉलो करें और जुड़ें!"}
        }
    };

    private static final String[][][] EN_BANK = {
        {
            {"One Percent Every Day"},
            {"START", "Big dreams do not need magic, they just need one brave first step.", "Start Small, Dream Big"},
            {"GRIND", "Even when nobody watches, daily practice builds unstoppable momentum.", "Daily 1% Progress"},
            {"BREAKTHROUGH", "Suddenly, the code clicks, the lights glow, and everything transforms.", "Consistency Creates Magic"},
            {"OUTRO", "Create something today that your future self will thank you for.", "Follow for Daily Stories!"}
        },
        {
            {"The Spark Inside Code"},
            {"IDEA", "Every great animation begins as a single spark inside pure logic.", "From Logic to Art"},
            {"MOTION", "Lines, curves, and colors come alive when math meets imagination.", "Math Meets Creativity"},
            {"POWER", "No heavy servers needed when your own device turns code into cinema.", "100% On-Device Cinema"},
            {"FINISH", "Keep building, keep sharing, and let your pixels tell your story.", "Like & Subscribe Now!"}
        },
        {
            {"Voyage Beyond The Stars"},
            {"LIFTOFF", "Engines roar as our tiny explorer leaves the glowing blue horizon.", "Mission Liftoff!"},
            {"ORBIT", "Through swirling neon nebulas, silence turns into pure wonder.", "Across the Cosmos"},
            {"DISCOVERY", "Curiosity is the fuel that carries small minds across entire galaxies.", "Curiosity Fuels Legends"},
            {"HOME", "Look up tonight and remember, you were built to explore.", "Stay Tuned for Part 2!"}
        },
        {
            {"Beat The Clock Smartly"},
            {"MORNING", "Every sunrise hands you twenty-four fresh hours on a clean canvas.", "24 Fresh Hours Daily"},
            {"SYSTEM", "Smart creators build systems once so their work runs effortlessly.", "Automate Your Craft"},
            {"IMPACT", "Small automated habits compound into massive creative freedom.", "Freedom Through Systems"},
            {"ACTION", "Start building your engine today and let consistency do the rest.", "Share With a Creator!"}
        }
    };
}
