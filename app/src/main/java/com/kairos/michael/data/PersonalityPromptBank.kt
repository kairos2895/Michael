package com.kairos.michael.data

import com.kairos.michael.model.PersonalityAxis
import com.kairos.michael.model.PromptFormat
import com.kairos.michael.model.PromptItem
import com.kairos.michael.model.ResponseRecord
import kotlin.random.Random

/**
 * Curated bank of timeless personality prompts across 7 axes.
 * Explicitly zero GK, zero trivia, and zero current events.
 * Mirror kept in web/prompts.js so phone and web share identical prompt IDs.
 */
object PersonalityPromptBank {

    val allPrompts: List<PromptItem> = listOf(
        // --- VOICE & PHRASING (18) ---
        PromptItem("v01", PersonalityAxis.VOICE, "friends", PromptFormat.FREE_TEXT,
            "A close friend texts 'you up?' at 1 AM when you're tired. Write the exact reply you'd send."),
        PromptItem("v02", PersonalityAxis.VOICE, "work", PromptFormat.FREE_TEXT,
            "Someone asks for a last-minute favor right before you log off. Write how you'd actually say no."),
        PromptItem("v03", PersonalityAxis.VOICE, "friends", PromptFormat.FREE_TEXT,
            "A friend asks to borrow money you suspect they'll be slow returning. Write your exact text."),
        PromptItem("v04", PersonalityAxis.VOICE, "general", PromptFormat.FREE_TEXT,
            "You genuinely disagree with a loud opinion in a group chat. Type the one-liner you'd drop (or say nothing)."),
        PromptItem("v05", PersonalityAxis.VOICE, "general", PromptFormat.FREE_TEXT,
            "Someone apologizes sincerely after messing up your day. What do you actually say back?"),
        PromptItem("v06", PersonalityAxis.VOICE, "friends", PromptFormat.FREE_TEXT,
            "Your friend shows you something they're proud of, and it's... mediocre. Write what comes out of your mouth."),
        PromptItem("v07", PersonalityAxis.VOICE, "work", PromptFormat.FREE_TEXT,
            "You catch a clear mistake in someone senior's work. Write the message you'd send them."),
        PromptItem("v08", PersonalityAxis.VOICE, "general", PromptFormat.FREE_TEXT,
            "Someone cancels plans 20 minutes before you leave. What do you text back vs. what do you think?"),
        PromptItem("v09", PersonalityAxis.VOICE, "humor", PromptFormat.FREE_TEXT,
            "Describe a really bad day in one sentence the way you'd tell a close friend."),
        PromptItem("v10", PersonalityAxis.VOICE, "general", PromptFormat.FREE_TEXT,
            "You forgot to reply to a message for four days. Write the exact message you finally send."),
        PromptItem("v11", PersonalityAxis.VOICE, "values", PromptFormat.FREE_TEXT,
            "Someone gives you an unexpected compliment that feels slightly awkward. How do you deflect or accept it?"),
        PromptItem("v12", PersonalityAxis.VOICE, "conflict", PromptFormat.FREE_TEXT,
            "A stranger cuts right in front of you in a long line. What do you actually say, if anything?"),
        PromptItem("v13", PersonalityAxis.VOICE, "friends", PromptFormat.FREE_TEXT,
            "Your friend sends a huge paragraph venting and asks 'am I overreacting?'. You think they are. Write your reply."),
        PromptItem("v14", PersonalityAxis.VOICE, "general", PromptFormat.FREE_TEXT,
            "Explain what you care most about right now in two casual sentences — no resume talk."),
        PromptItem("v15", PersonalityAxis.VOICE, "work", PromptFormat.FREE_TEXT,
            "A project deadline you knew was unrealistic just slipped. Write the update message you'd send."),
        PromptItem("v16", PersonalityAxis.VOICE, "humor", PromptFormat.FREE_TEXT,
            "What phrases or words do you instinctively overuse when texting?"),
        PromptItem("v17", PersonalityAxis.VOICE, "general", PromptFormat.FREE_TEXT,
            "Someone asks 'how are you really doing?' on a stressful week. Write your honest default answer."),
        PromptItem("v18", PersonalityAxis.VOICE, "solo", PromptFormat.FREE_TEXT,
            "Give your past self from two years ago one blunt sentence of advice — in your actual voice."),

        // --- MICRO-DILEMMAS (18) ---
        PromptItem("d01", PersonalityAxis.DILEMMA, "work", PromptFormat.FREE_TEXT,
            "Someone gets credit for your idea in a small meeting. What do you actually do — not the textbook answer?",
            followUpIfShort = "Would your move change if it happened in front of strangers vs. close teammates?"),
        PromptItem("d02", PersonalityAxis.DILEMMA, "values", PromptFormat.CHOICE,
            "You find a wallet with cash and an ID while already running late. Your real reflex?",
            options = listOf("Stop and return it myself", "Leave it somewhere safe and message them", "Hand it to nearby staff/security", "Ignore it — can't risk being late")),
        PromptItem("d03", PersonalityAxis.DILEMMA, "friends", PromptFormat.FREE_TEXT,
            "You hear a friend talking unfairly behind another friend's back. Do you speak up, tell the other friend, or stay out?"),
        PromptItem("d04", PersonalityAxis.DILEMMA, "money", PromptFormat.CHOICE,
            "A waiter undercharges you noticeably by mistake at a busy place. What do you actually do?",
            options = listOf("Always point it out", "Point it out only if it's a small shop", "Tip extra and leave it", "Keep quiet and move on")),
        PromptItem("d05", PersonalityAxis.DILEMMA, "work", PromptFormat.CHOICE,
            "You can ship something 90% polished today or 100% polished next week — nobody asked for perfection.",
            options = listOf("Ship 90% now, fix later", "Wait and hit 100%", "Ask if polish matters first", "Ship 90% only if it's reversible")),
        PromptItem("d06", PersonalityAxis.DILEMMA, "conflict", PromptFormat.FREE_TEXT,
            "Someone snaps at you clearly because they're having a terrible day, not because of you. How do you handle it?"),
        PromptItem("d07", PersonalityAxis.DILEMMA, "values", PromptFormat.CHOICE,
            "You promised to help someone move/prep this weekend, then got a rare invite to something you'd love.",
            options = listOf("Keep my original promise", "Ask honestly if they can manage", "Split the day for both", "Cancel the promise if it's really rare")),
        PromptItem("d08", PersonalityAxis.DILEMMA, "general", PromptFormat.FREE_TEXT,
            "A small white lie would save someone's feelings with zero harm. Do you still tell the truth? Where's your line?"),
        PromptItem("d09", PersonalityAxis.DILEMMA, "work", PromptFormat.CHOICE,
            "A teammate quietly slacks while everyone hits the deadline together. Your instinct?",
            options = listOf("Cover quietly and remember it", "Bring it up 1-on-1 gently", "Call it out directly", "Let results speak, don't rescue them next time")),
        PromptItem("d10", PersonalityAxis.DILEMMA, "money", PromptFormat.FREE_TEXT,
            "A family member insists on buying you something expensive you don't actually like. How do you respond?"),
        PromptItem("d11", PersonalityAxis.DILEMMA, "values", PromptFormat.CHOICE,
            "You can erase one awkward mistake you made, or keep it because of the lesson.",
            options = listOf("Keep it for the lesson", "Erase it instantly", "Depends if it hurt someone else", "Keep the memory, undo the fallout")),
        PromptItem("d12", PersonalityAxis.DILEMMA, "friends", PromptFormat.FREE_TEXT,
            "You realize you've completely outgrown a long-time friend. Do you fade out slowly or say something directly?"),
        PromptItem("d13", PersonalityAxis.DILEMMA, "solo", PromptFormat.CHOICE,
            "Halfway through a hyped movie or book, you're bored out of your mind.",
            options = listOf("Finish it anyway", "Drop it immediately", "Check the ending summary", "Put it on background while scrolling")),
        PromptItem("d14", PersonalityAxis.DILEMMA, "conflict", PromptFormat.FREE_TEXT,
            "You win an argument cleanly — and immediately realize the other person feels humiliated. What happens next?"),
        PromptItem("d15", PersonalityAxis.DILEMMA, "work", PromptFormat.CHOICE,
            "You're stuck between a boring stable path and a risky path that excites you.",
            options = listOf("Build safety net, then jump", "Take the risky path now", "Pick stability and enjoy hobbies", "Negotiate a middle hybrid")),
        PromptItem("d16", PersonalityAxis.DILEMMA, "general", PromptFormat.FREE_TEXT,
            "What rule do you happily bend when nobody's hurt, and what rule do you almost never bend?"),
        PromptItem("d17", PersonalityAxis.DILEMMA, "friends", PromptFormat.CHOICE,
            "Someone repeatedly gives unsolicited advice you didn't ask for.",
            options = listOf("Smile, nod, ignore", "Say 'just venting right now'", "Push back playfully", "Stop sharing problems with them")),
        PromptItem("d18", PersonalityAxis.DILEMMA, "values", PromptFormat.FREE_TEXT,
            "If telling the uncomfortable truth cost you comfort vs. staying quiet cost you self-respect, which breaks first?"),

        // --- PRIORITIES & FORCED RANKINGS (16) ---
        PromptItem("p01", PersonalityAxis.PRIORITIES, "solo", PromptFormat.RANKING,
            "Your weekend got derailed. Pick up to 2 things you refuse to give up.",
            options = listOf("Proper sleep", "Uninterrupted silence", "Time with close people", "Finishing a personal project", "Saving money")),
        PromptItem("p02", PersonalityAxis.PRIORITIES, "work", PromptFormat.RANKING,
            "Pick the 2 traits you value most in people you work with.",
            options = listOf("Honest bluntness", "Calm reliability", "Sharp creativity", "Warm empathy", "Fast execution")),
        PromptItem("p03", PersonalityAxis.PRIORITIES, "values", PromptFormat.RANKING,
            "Pick 2 things that actually define a 'good week' for you.",
            options = listOf("Zero stress spikes", "Learning something real", "Meaningful hangout", "Clear progress on goals", "Plenty of rest")),
        PromptItem("p04", PersonalityAxis.PRIORITIES, "money", PromptFormat.CHOICE,
            "Given extra surprise cash with no rules, where does your head go first?",
            options = listOf("Save/invest most of it", "Upgrade daily comfort/gear", "Spend on an experience/trip", "Split between saving and a treat")),
        PromptItem("p05", PersonalityAxis.PRIORITIES, "general", PromptFormat.RANKING,
            "Pick the 2 things that drain your energy fastest.",
            options = listOf("Forced small talk", "Pointless meetings", "Indecisive people", "Constant noise", "Unclear expectations")),
        PromptItem("p06", PersonalityAxis.PRIORITIES, "friends", PromptFormat.RANKING,
            "In a close friendship, pick 2 non-negotiables.",
            options = listOf("Loyalty when absent", "Shared humor", "Total honesty", "Zero guilt for slow replies", "Showing up in emergencies")),
        PromptItem("p07", PersonalityAxis.PRIORITIES, "solo", PromptFormat.CHOICE,
            "One free evening with zero obligations. First honest instinct?",
            options = listOf("Stay in and recharge solo", "Build/tinker on something", "Go out with 1-2 people", "Do something spontaneous outside")),
        PromptItem("p08", PersonalityAxis.PRIORITIES, "values", PromptFormat.CHOICE,
            "Would you rather be deeply respected by a few or broadly liked by many?",
            options = listOf("Respected by a few", "Liked by many", "Respect first, warmth second", "Honestly just left alone in peace")),
        PromptItem("p09", PersonalityAxis.PRIORITIES, "stress", PromptFormat.RANKING,
            "When overwhelmed, pick 2 things you instinctively cut first.",
            options = listOf("Social replies", "Sleep hours", "Chores/tidiness", "Hobbies", "Healthy food")),
        PromptItem("p10", PersonalityAxis.PRIORITIES, "work", PromptFormat.CHOICE,
            "What bothers you more in a project?",
            options = listOf("Ugly/sloppy craftsmanship", "Slow unnecessary process", "Unfair credit", "Solving the wrong problem")),
        PromptItem("p11", PersonalityAxis.PRIORITIES, "values", PromptFormat.FREE_TEXT,
            "What's something most people chase hard that genuinely does nothing for you?"),
        PromptItem("p12", PersonalityAxis.PRIORITIES, "general", PromptFormat.CHOICE,
            "When buying everyday things, which wins most often?",
            options = listOf("Lowest fair price", "Buy once, lasts forever", "Best feel/aesthetics", "Zero hassle/convenience")),
        PromptItem("p13", PersonalityAxis.PRIORITIES, "solo", PromptFormat.RANKING,
            "Pick 2 comforts you notice immediately when they're missing.",
            options = listOf("Good food", "Quiet room", "Fast devices/internet", "Predictable schedule", "Fresh air")),
        PromptItem("p14", PersonalityAxis.PRIORITIES, "friends", PromptFormat.CHOICE,
            "What makes you drop everything faster?",
            options = listOf("A friend clearly hurting", "A rare opportunity for myself", "A promise I gave earlier", "An urgent problem I can actually fix")),
        PromptItem("p15", PersonalityAxis.PRIORITIES, "values", PromptFormat.FREE_TEXT,
            "Name a quiet luxury in daily life you'd defend aggressively."),
        PromptItem("p16", PersonalityAxis.PRIORITIES, "stress", PromptFormat.CHOICE,
            "Forced choice when exhausted: what wins?",
            options = listOf("Finish the task so mind is clear", "Sleep now, deal with it sharp tomorrow", "Half-do it just to check the box", "Push deadline honestly")),

        // --- SOCIAL ENERGY & BOUNDARIES (18) ---
        PromptItem("s01", PersonalityAxis.SOCIAL, "friends", PromptFormat.FREE_TEXT,
            "How do you actually end a conversation that's dragging without making it awkward?"),
        PromptItem("s02", PersonalityAxis.SOCIAL, "general", PromptFormat.CHOICE,
            "At a gathering where you only know one person who wanders off, what do you do?",
            options = listOf("Find the food/corner and observe", "Strike up chat with someone solo", "Wait on phone looking busy", "Leave earlier than planned")),
        PromptItem("s03", PersonalityAxis.SOCIAL, "conflict", PromptFormat.CHOICE,
            "When upset with someone you care about, your first 2 hours look like:",
            options = listOf("Go quiet and process alone", "Talk it out immediately", "Act normal, stew quietly", "Vent to someone else first")),
        PromptItem("s04", PersonalityAxis.SOCIAL, "friends", PromptFormat.CHOICE,
            "How do you prefer people show up when you're stressed?",
            options = listOf("Just sit quietly / distract me", "Give practical solutions", "Ask questions and listen", "Give me space until I surface")),
        PromptItem("s05", PersonalityAxis.SOCIAL, "general", PromptFormat.FREE_TEXT,
            "What instantly makes you trust a new person — and what instantly makes your guard go up?"),
        PromptItem("s06", PersonalityAxis.SOCIAL, "work", PromptFormat.CHOICE,
            "Group project with strangers: which role do you naturally slip into?",
            options = listOf("Quietly build the hard part", "Organize & steer the plan", "Keep vibes smooth & mediate", "Challenge weak ideas early")),
        PromptItem("s07", PersonalityAxis.SOCIAL, "friends", PromptFormat.CHOICE,
            "Preferred texting cadence with close friends?",
            options = listOf("Instant back-and-forth bursts", "Thoughtful reply hours later", "Voice notes / calls", "Memes now, deep talks in person")),
        PromptItem("s08", PersonalityAxis.SOCIAL, "conflict", PromptFormat.FREE_TEXT,
            "What's the fastest way someone can make you shut down emotionally in a disagreement?"),
        PromptItem("s09", PersonalityAxis.SOCIAL, "general", PromptFormat.CHOICE,
            "Do you prefer plans locked a week out or decided the same day?",
            options = listOf("Locked well ahead", "Decided same day", "Loose plan, firm time", "Depends on who it's with")),
        PromptItem("s10", PersonalityAxis.SOCIAL, "friends", PromptFormat.FREE_TEXT,
            "When someone you like forgets something small that mattered to you, do you mention it or swallow it?"),
        PromptItem("s11", PersonalityAxis.SOCIAL, "solo", PromptFormat.CHOICE,
            "After a full day around lots of people, you usually feel:",
            options = listOf("Wired and energized", "Content, ready for quiet", "Completely drained", "Depends entirely on the crowd")),
        PromptItem("s12", PersonalityAxis.SOCIAL, "general", PromptFormat.FREE_TEXT,
            "What makes a hangout genuinely memorable to you instead of just 'fine'?"),
        PromptItem("s13", PersonalityAxis.SOCIAL, "conflict", PromptFormat.CHOICE,
            "If you know you were wrong in an argument, how easily do you apologize?",
            options = listOf("Right away, clearly", "After cooling down a bit", "Awkwardly through actions", "Takes a while — pride kicks in")),
        PromptItem("s14", PersonalityAxis.SOCIAL, "work", PromptFormat.FREE_TEXT,
            "What kind of feedback lands best with you, and what kind makes you defensive?"),
        PromptItem("s15", PersonalityAxis.SOCIAL, "friends", PromptFormat.CHOICE,
            "Someone unexpectedly calls instead of texting. Honest gut reaction?",
            options = listOf("Pick up happily", "Watch it ring, then text 'sup?'", "Pick up annoyed", "Only answer if it's my top 3 people")),
        PromptItem("s16", PersonalityAxis.SOCIAL, "general", PromptFormat.FREE_TEXT,
            "How do you usually tell when you've said 'yes' to too many things for other people?"),
        PromptItem("s17", PersonalityAxis.SOCIAL, "conflict", PromptFormat.CHOICE,
            "Do you confront tension early or wait to see if it blows over?",
            options = listOf("Confront early and clear", "Wait and see first", "Drop subtle hints", "Avoid unless it repeats")),
        PromptItem("s18", PersonalityAxis.SOCIAL, "friends", PromptFormat.FREE_TEXT,
            "What's the easiest way for someone to stay in your good books for years?"),

        // --- DECISION HEURISTICS (16) ---
        PromptItem("h01", PersonalityAxis.HEURISTICS, "money", PromptFormat.CHOICE,
            "Buying something pricey: what's your actual process?",
            options = listOf("Research rabbit hole for weeks", "Gut check + 1 review check", "Ask one person I trust", "Sleep on it once, then decide")),
        PromptItem("h02", PersonalityAxis.HEURISTICS, "stress", PromptFormat.CHOICE,
            "When five things hit at once, where do you start?",
            options = listOf("Fastest 2-minute wins first", "Biggest/ugliest problem first", "Whatever has a hard deadline", "Freeze for a bit, then list everything")),
        PromptItem("h03", PersonalityAxis.HEURISTICS, "general", PromptFormat.FREE_TEXT,
            "Think of the last big choice that went well. Did you decide with spreadsheets, gut feeling, or stubbornness?"),
        PromptItem("h04", PersonalityAxis.HEURISTICS, "work", PromptFormat.CHOICE,
            "Learning a brand-new skill: how do you actually start?",
            options = listOf("Jump in, break things, search", "Read/watch fundamentals first", "Reverse-engineer a working example", "Find someone who does it well")),
        PromptItem("h05", PersonalityAxis.HEURISTICS, "general", PromptFormat.CHOICE,
            "Too many menu/app/travel options with zero clear winner. Your move?",
            options = listOf("Pick a safe familiar default", "Eliminate worst until 1 left", "Delegate choice to someone else", "Roll with the weirdest option")),
        PromptItem("h06", PersonalityAxis.HEURISTICS, "values", PromptFormat.FREE_TEXT,
            "What mental rule stops you from spiraling when you're overthinking?"),
        PromptItem("h07", PersonalityAxis.HEURISTICS, "work", PromptFormat.CHOICE,
            "When someone says 'trust me, it'll work' without proof:",
            options = listOf("Verify quietly myself", "Ask for the reasoning politely", "Trust if track record is solid", "Hard no without evidence")),
        PromptItem("h08", PersonalityAxis.HEURISTICS, "solo", PromptFormat.CHOICE,
            "Your energy dips mid-afternoon on a day that still matters. Fix?",
            options = listOf("Walk / cold water / reset", "Power through with caffeine", "Short nap or lie down", "Switch to easier mechanical tasks")),
        PromptItem("h09", PersonalityAxis.HEURISTICS, "general", PromptFormat.FREE_TEXT,
            "What red flag tells you to quit a plan early instead of sunk-costing it?"),
        PromptItem("h10", PersonalityAxis.HEURISTICS, "money", PromptFormat.CHOICE,
            "Something breaks that could be fixed with 3 hours of DIY or replaced cheaply.",
            options = listOf("DIY — principle & curiosity", "Replace — time costs more", "Try DIY for 20 min, then buy", "Fix only if it feels wasteful otherwise")),
        PromptItem("h11", PersonalityAxis.HEURISTICS, "general", PromptFormat.CHOICE,
            "When planning a trip or event:",
            options = listOf("Every hour mapped out", "Just flights/stay, wing the rest", "Pin a bunch of ideas, pick live", "Let someone else lead, I adapt")),
        PromptItem("h12", PersonalityAxis.HEURISTICS, "work", PromptFormat.FREE_TEXT,
            "What's your honest filter for deciding whether a piece of advice is worth taking?"),
        PromptItem("h13", PersonalityAxis.HEURISTICS, "stress", PromptFormat.CHOICE,
            "You make a dumb mistake that nobody noticed yet.",
            options = listOf("Flag it & fix it cleanly", "Quietly fix it myself", "Check if it actually matters first", "Wait to see if anyone flags it")),
        PromptItem("h14", PersonalityAxis.HEURISTICS, "solo", PromptFormat.CHOICE,
            "Best ideas usually hit you when:",
            options = listOf("Shower / walking / drifting off", "Focused deep session", "Talking out loud to someone", "Annoyed by a broken workflow")),
        PromptItem("h15", PersonalityAxis.HEURISTICS, "general", PromptFormat.FREE_TEXT,
            "What's a habit you've tried building three times and keep dropping — and why?"),
        PromptItem("h16", PersonalityAxis.HEURISTICS, "values", PromptFormat.CHOICE,
            "Do you trust first impressions or give people long grace periods?",
            options = listOf("Trust first impression strongly", "Long grace period", "Notice first impression, keep open", "Wait to see how they act under stress")),

        // --- HUMOR & TASTE (16) ---
        PromptItem("t01", PersonalityAxis.TASTE, "humor", PromptFormat.FREE_TEXT,
            "What kind of joke makes you genuinely laugh vs. just polite-laugh?"),
        PromptItem("t02", PersonalityAxis.TASTE, "humor", PromptFormat.CHOICE,
            "Pick the humor style closest to yours.",
            options = listOf("Dry deadpan", "Absurd/chaotic", "Sharp sarcasm", "Wholesome & self-deprecating")),
        PromptItem("t03", PersonalityAxis.TASTE, "solo", PromptFormat.FREE_TEXT,
            "Describe your ideal vibe for a rainy evening with nowhere to be."),
        PromptItem("t04", PersonalityAxis.TASTE, "general", PromptFormat.FREE_TEXT,
            "What tiny everyday annoyance irritates you way more than it logically should?"),
        PromptItem("t05", PersonalityAxis.TASTE, "general", PromptFormat.CHOICE,
            "Aesthetically, your space/things lean toward:",
            options = listOf("Minimal & clean", "Cozy & lived-in", "Utilitarian — function over looks", "Organized chaos I understand")),
        PromptItem("t06", PersonalityAxis.TASTE, "solo", PromptFormat.FREE_TEXT,
            "What kind of story, theme, or fictional character archetype always hooks you?"),
        PromptItem("t07", PersonalityAxis.TASTE, "humor", PromptFormat.CHOICE,
            "When you're stressed, which humor hits right?",
            options = listOf("Making fun of the situation", "Dumb absurd clips/memes", "Honestly no jokes — let me focus", "Roasting myself lightly")),
        PromptItem("t08", PersonalityAxis.TASTE, "general", PromptFormat.FREE_TEXT,
            "What's an unpopular opinion you hold on food, habits, or everyday life (zero politics)?"),
        PromptItem("t09", PersonalityAxis.TASTE, "solo", PromptFormat.CHOICE,
            "Pick your comfort atmosphere.",
            options = listOf("Late-night quiet & lights off", "Early crisp morning", "Loud café buzz", "Open sky / wind / nature")),
        PromptItem("t10", PersonalityAxis.TASTE, "general", PromptFormat.FREE_TEXT,
            "What design choice in apps, objects, or rooms instantly delights you?"),
        PromptItem("t11", PersonalityAxis.TASTE, "humor", PromptFormat.FREE_TEXT,
            "What compliment about your vibe or personality would actually make your whole day?"),
        PromptItem("t12", PersonalityAxis.TASTE, "general", PromptFormat.CHOICE,
            "Pick the trait that ruins something good fastest.",
            options = listOf("Trying too hard to impress", "Fake enthusiasm", "Clutter and noise", "Sloppy details")),
        PromptItem("t13", PersonalityAxis.TASTE, "solo", PromptFormat.FREE_TEXT,
            "If your brain had a recurring background soundtrack mood, what would it feel like?"),
        PromptItem("t14", PersonalityAxis.TASTE, "general", PromptFormat.FREE_TEXT,
            "What kind of small craftsmanship makes you pause and think 'whoever made this actually cared'?"),
        PromptItem("t15", PersonalityAxis.TASTE, "humor", PromptFormat.CHOICE,
            "Teasing in friendships:",
            options = listOf("Love it — basically affection", "Light only, never personal", "Prefer warm straight talk", "Dish it out, secretly soft inside")),
        PromptItem("t16", PersonalityAxis.TASTE, "general", PromptFormat.FREE_TEXT,
            "What completely harmless thing gives you disproportionate joy?"),

        // --- SELF-MODEL & REFLECTION (18) ---
        PromptItem("r01", PersonalityAxis.REFLECTION, "solo", PromptFormat.FREE_TEXT,
            "What do people misunderstand about you most often at first?"),
        PromptItem("r02", PersonalityAxis.REFLECTION, "stress", PromptFormat.FREE_TEXT,
            "What subtle clue tells you — before anyone else notices — that you're burning out?"),
        PromptItem("r03", PersonalityAxis.REFLECTION, "values", PromptFormat.FREE_TEXT,
            "When are you most proud of yourself: quiet discipline nobody sees, or big visible wins? Why?"),
        PromptItem("r04", PersonalityAxis.REFLECTION, "solo", PromptFormat.CHOICE,
            "When you procrastinate, it's usually because:",
            options = listOf("Task feels vague/overwhelming", "Worried it won't turn out great", "Just genuinely bored by it", "Waiting for deadline adrenaline")),
        PromptItem("r05", PersonalityAxis.REFLECTION, "values", PromptFormat.FREE_TEXT,
            "What kind of person do you secretly admire even if you don't want their exact life?"),
        PromptItem("r06", PersonalityAxis.REFLECTION, "stress", PromptFormat.FREE_TEXT,
            "What makes you calm down reliably when your head is racing?"),
        PromptItem("r07", PersonalityAxis.REFLECTION, "solo", PromptFormat.CHOICE,
            "How quickly do you bounce back after embarrassing yourself?",
            options = listOf("Laugh it off in minutes", "Think about it for days", "Replays randomly at 2 AM years later", "Only hurts if it was around people I respect")),
        PromptItem("r08", PersonalityAxis.REFLECTION, "values", PromptFormat.FREE_TEXT,
            "What's a contradiction inside your own personality that you've accepted?"),
        PromptItem("r09", PersonalityAxis.REFLECTION, "work", PromptFormat.CHOICE,
            "What drives your best effort?",
            options = listOf("Curiosity & genuine interest", "Not letting down people who count on me", "Proving something to myself", "Clean sense of momentum")),
        PromptItem("r10", PersonalityAxis.REFLECTION, "solo", PromptFormat.FREE_TEXT,
            "Describe a version of yourself you've happily grown out of."),
        PromptItem("r11", PersonalityAxis.REFLECTION, "stress", PromptFormat.CHOICE,
            "When things go sideways, your inner narrator sounds like:",
            options = listOf("Blunt problem solver", "Harsh self-critic", "Dry comedian coping", "Quiet fatalist until morning")),
        PromptItem("r12", PersonalityAxis.REFLECTION, "values", PromptFormat.FREE_TEXT,
            "What feels non-negotiably 'you' — the thing you'd never want an AI clone to flatten out?"),
        PromptItem("r13", PersonalityAxis.REFLECTION, "solo", PromptFormat.CHOICE,
            "How do you usually track growth?",
            options = listOf("Comparing to who I was a year ago", "Hard milestones/outputs", "How calm I feel day to day", "Hardly ever stop to measure")),
        PromptItem("r14", PersonalityAxis.REFLECTION, "general", PromptFormat.FREE_TEXT,
            "What question do you wish someone would actually ask you more often?"),
        PromptItem("r15", PersonalityAxis.REFLECTION, "values", PromptFormat.FREE_TEXT,
            "Name one strength of yours that turns into a flaw when you push it too far."),
        PromptItem("r16", PersonalityAxis.REFLECTION, "solo", PromptFormat.CHOICE,
            "When you make a big promise to yourself:",
            options = listOf("Treat it strictly like a contract", "Start strong, adjust halfway", "Need external stakes to stick", "Works only if it fits my identity")),
        PromptItem("r17", PersonalityAxis.REFLECTION, "friends", PromptFormat.FREE_TEXT,
            "What do you think close friends count on you for without even realizing they say it?"),
        PromptItem("r18", PersonalityAxis.REFLECTION, "values", PromptFormat.FREE_TEXT,
            "If you could guarantee one quiet feeling for the rest of your life, what would it be?")
    )

    fun axisCoverageCounts(responses: List<ResponseRecord>): Map<PersonalityAxis, Int> {
        val counts = PersonalityAxis.entries.associateWith { 0 }.toMutableMap()
        responses.forEach { rec ->
            val axis = PersonalityAxis.fromId(rec.axis)
            counts[axis] = (counts[axis] ?: 0) + 1
        }
        return counts
    }

    /**
     * Selects up to [count] unseen prompts balanced toward under-represented personality axes,
     * mixing fast choice/ranking cards with free-text voice cards so a 10-card run feels breezy.
     */
    fun pickBalancedDeck(
        existingResponses: List<ResponseRecord>,
        skippedPromptIds: Set<String>,
        count: Int,
        random: Random = Random.Default
    ): List<PromptItem> {
        val answeredIds = existingResponses.mapTo(mutableSetOf()) { it.promptId }
        val pool = allPrompts.filter { it.id !in answeredIds && it.id !in skippedPromptIds }
            .ifEmpty {
                // Allow revisiting skipped prompts before repeating answered ones.
                allPrompts.filter { it.id !in answeredIds }
            }
            .ifEmpty { allPrompts }

        val counts = axisCoverageCounts(existingResponses).toMutableMap()
        val chosen = mutableListOf<PromptItem>()
        val remaining = pool.toMutableList()

        while (chosen.size < count && remaining.isNotEmpty()) {
            // Find minimum-coverage axis among remaining prompts.
            val minCount = remaining.minOf { counts[it.axis] ?: 0 }
            val candidates = remaining.filter { (counts[it.axis] ?: 0) == minCount }

            // Favor rhythm: alternate quick choice/ranking cards with free-text cards.
            val wantQuick = chosen.size % 2 == 1
            val rhythmPool = candidates.filter {
                if (wantQuick) it.format != PromptFormat.FREE_TEXT else it.format == PromptFormat.FREE_TEXT
            }.ifEmpty { candidates }

            val pick = rhythmPool[random.nextInt(rhythmPool.size)]
            chosen.add(pick)
            remaining.remove(pick)
            counts[pick.axis] = (counts[pick.axis] ?: 0) + 1
        }
        return chosen
    }

    /**
     * Deterministic ~15% holdout assignment per (personaId, promptId) so evaluation holdouts
     * stay consistent across exports and training runs without ever leaking into training.
     */
    fun isHoldoutPrompt(personaId: String, promptId: String): Boolean {
        val key = "$personaId|$promptId"
        var hash = 2166136261L
        for (ch in key) {
            hash = (hash xor ch.code.toLong()) * 16777619L
            hash = hash and 0xFFFFFFFFL
        }
        return (hash % 20L) < 3L // 15%
    }
}
