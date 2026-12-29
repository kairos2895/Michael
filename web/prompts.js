/* Shared timeless personality prompts (zero GK, zero current events).
 * Prompt IDs match Android PersonalityPromptBank.kt so cross-device merges never duplicate.
 */
(function () {
  "use strict";

  const AXES = [
    { id: "voice", label: "Voice & Phrasing" },
    { id: "dilemma", label: "Micro-Dilemmas" },
    { id: "priorities", label: "Priorities" },
    { id: "social", label: "Social Energy" },
    { id: "heuristics", label: "Decision Habits" },
    { id: "taste", label: "Humor & Taste" },
    { id: "reflection", label: "Self-Model" },
  ];

  const PROMPTS = [
    { id: "v01", axis: "voice", contextTag: "friends", format: "text", question: "A close friend texts 'you up?' at 1 AM when you're tired. Write the exact reply you'd send." },
    { id: "v02", axis: "voice", contextTag: "work", format: "text", question: "Someone asks for a last-minute favor right before you log off. Write how you'd actually say no." },
    { id: "v03", axis: "voice", contextTag: "friends", format: "text", question: "A friend asks to borrow money you suspect they'll be slow returning. Write your exact text." },
    { id: "v04", axis: "voice", contextTag: "general", format: "text", question: "You genuinely disagree with a loud opinion in a group chat. Type the one-liner you'd drop (or say nothing)." },
    { id: "v05", axis: "voice", contextTag: "general", format: "text", question: "Someone apologizes sincerely after messing up your day. What do you actually say back?" },
    { id: "v06", axis: "voice", contextTag: "friends", format: "text", question: "Your friend shows you something they're proud of, and it's... mediocre. Write what comes out of your mouth." },
    { id: "v07", axis: "voice", contextTag: "work", format: "text", question: "You catch a clear mistake in someone senior's work. Write the message you'd send them." },
    { id: "v08", axis: "voice", contextTag: "general", format: "text", question: "Someone cancels plans 20 minutes before you leave. What do you text back vs. what do you think?" },
    { id: "v10", axis: "voice", contextTag: "general", format: "text", question: "You forgot to reply to a message for four days. Write the exact message you finally send." },
    { id: "v13", axis: "voice", contextTag: "friends", format: "text", question: "Your friend sends a huge paragraph venting and asks 'am I overreacting?'. You think they are. Write your reply." },
    { id: "v17", axis: "voice", contextTag: "general", format: "text", question: "Someone asks 'how are you really doing?' on a stressful week. Write your honest default answer." },
    { id: "v18", axis: "voice", contextTag: "solo", format: "text", question: "Give your past self from two years ago one blunt sentence of advice — in your actual voice." },

    { id: "d01", axis: "dilemma", contextTag: "work", format: "text", question: "Someone gets credit for your idea in a small meeting. What do you actually do — not the textbook answer?", followUpIfShort: "Would your move change if it happened in front of strangers vs. close teammates?" },
    { id: "d02", axis: "dilemma", contextTag: "values", format: "choice", question: "You find a wallet with cash and an ID while already running late. Your real reflex?", options: ["Stop and return it myself", "Leave it somewhere safe and message them", "Hand it to nearby staff/security", "Ignore it — can't risk being late"] },
    { id: "d04", axis: "dilemma", contextTag: "money", format: "choice", question: "A waiter undercharges you noticeably by mistake at a busy place. What do you actually do?", options: ["Always point it out", "Point it out only if it's a small shop", "Tip extra and leave it", "Keep quiet and move on"] },
    { id: "d05", axis: "dilemma", contextTag: "work", format: "choice", question: "You can ship something 90% polished today or 100% polished next week — nobody asked for perfection.", options: ["Ship 90% now, fix later", "Wait and hit 100%", "Ask if polish matters first", "Ship 90% only if it's reversible"] },
    { id: "d08", axis: "dilemma", contextTag: "general", format: "text", question: "A small white lie would save someone's feelings with zero harm. Do you still tell the truth? Where's your line?" },
    { id: "d13", axis: "dilemma", contextTag: "solo", format: "choice", question: "Halfway through a hyped movie or book, you're bored out of your mind.", options: ["Finish it anyway", "Drop it immediately", "Check the ending summary", "Put it on background while scrolling"] },
    { id: "d14", axis: "dilemma", contextTag: "conflict", format: "text", question: "You win an argument cleanly — and immediately realize the other person feels humiliated. What happens next?" },

    { id: "p01", axis: "priorities", contextTag: "solo", format: "ranking", question: "Your weekend got derailed. Pick up to 2 things you refuse to give up.", options: ["Proper sleep", "Uninterrupted silence", "Time with close people", "Finishing a personal project", "Saving money"] },
    { id: "p02", axis: "priorities", contextTag: "work", format: "ranking", question: "Pick the 2 traits you value most in people you work with.", options: ["Honest bluntness", "Calm reliability", "Sharp creativity", "Warm empathy", "Fast execution"] },
    { id: "p03", axis: "priorities", contextTag: "values", format: "ranking", question: "Pick 2 things that actually define a 'good week' for you.", options: ["Zero stress spikes", "Learning something real", "Meaningful hangout", "Clear progress on goals", "Plenty of rest"] },
    { id: "p05", axis: "priorities", contextTag: "general", format: "ranking", question: "Pick the 2 things that drain your energy fastest.", options: ["Forced small talk", "Pointless meetings", "Indecisive people", "Constant noise", "Unclear expectations"] },
    { id: "p08", axis: "priorities", contextTag: "values", format: "choice", question: "Would you rather be deeply respected by a few or broadly liked by many?", options: ["Respected by a few", "Liked by many", "Respect first, warmth second", "Honestly just left alone in peace"] },
    { id: "p11", axis: "priorities", contextTag: "values", format: "text", question: "What's something most people chase hard that genuinely does nothing for you?" },

    { id: "s01", axis: "social", contextTag: "friends", format: "text", question: "How do you actually end a conversation that's dragging without making it awkward?" },
    { id: "s03", axis: "social", contextTag: "conflict", format: "choice", question: "When upset with someone you care about, your first 2 hours look like:", options: ["Go quiet and process alone", "Talk it out immediately", "Act normal, stew quietly", "Vent to someone else first"] },
    { id: "s04", axis: "social", contextTag: "friends", format: "choice", question: "How do you prefer people show up when you're stressed?", options: ["Just sit quietly / distract me", "Give practical solutions", "Ask questions and listen", "Give me space until I surface"] },
    { id: "s05", axis: "social", contextTag: "general", format: "text", question: "What instantly makes you trust a new person — and what instantly makes your guard go up?" },
    { id: "s11", axis: "social", contextTag: "solo", format: "choice", question: "After a full day around lots of people, you usually feel:", options: ["Wired and energized", "Content, ready for quiet", "Completely drained", "Depends entirely on the crowd"] },
    { id: "s15", axis: "social", contextTag: "friends", format: "choice", question: "Someone unexpectedly calls instead of texting. Honest gut reaction?", options: ["Pick up happily", "Watch it ring, then text 'sup?'", "Pick up annoyed", "Only answer if it's my top 3 people"] },

    { id: "h01", axis: "heuristics", contextTag: "money", format: "choice", question: "Buying something pricey: what's your actual process?", options: ["Research rabbit hole for weeks", "Gut check + 1 review check", "Ask one person I trust", "Sleep on it once, then decide"] },
    { id: "h02", axis: "heuristics", contextTag: "stress", format: "choice", question: "When five things hit at once, where do you start?", options: ["Fastest 2-minute wins first", "Biggest/ugliest problem first", "Whatever has a hard deadline", "Freeze for a bit, then list everything"] },
    { id: "h04", axis: "heuristics", contextTag: "work", format: "choice", question: "Learning a brand-new skill: how do you actually start?", options: ["Jump in, break things, search", "Read/watch fundamentals first", "Reverse-engineer a working example", "Find someone who does it well"] },
    { id: "h06", axis: "heuristics", contextTag: "values", format: "text", question: "What mental rule stops you from spiraling when you're overthinking?" },
    { id: "h09", axis: "heuristics", contextTag: "general", format: "text", question: "What red flag tells you to quit a plan early instead of sunk-costing it?" },
    { id: "h11", axis: "heuristics", contextTag: "general", format: "choice", question: "When planning a trip or event:", options: ["Every hour mapped out", "Just flights/stay, wing the rest", "Pin a bunch of ideas, pick live", "Let someone else lead, I adapt"] },

    { id: "t01", axis: "taste", contextTag: "humor", format: "text", question: "What kind of joke makes you genuinely laugh vs. just polite-laugh?" },
    { id: "t02", axis: "taste", contextTag: "humor", format: "choice", question: "Pick the humor style closest to yours.", options: ["Dry deadpan", "Absurd/chaotic", "Sharp sarcasm", "Wholesome & self-deprecating"] },
    { id: "t03", axis: "taste", contextTag: "solo", format: "text", question: "Describe your ideal vibe for a rainy evening with nowhere to be." },
    { id: "t04", axis: "taste", contextTag: "general", format: "text", question: "What tiny everyday annoyance irritates you way more than it logically should?" },
    { id: "t05", axis: "taste", contextTag: "general", format: "choice", question: "Aesthetically, your space/things lean toward:", options: ["Minimal & clean", "Cozy & lived-in", "Utilitarian — function over looks", "Organized chaos I understand"] },
    { id: "t08", axis: "taste", contextTag: "general", format: "text", question: "What's an unpopular opinion you hold on food, habits, or everyday life (zero politics)?" },

    { id: "r01", axis: "reflection", contextTag: "solo", format: "text", question: "What do people misunderstand about you most often at first?" },
    { id: "r02", axis: "reflection", contextTag: "stress", format: "text", question: "What subtle clue tells you — before anyone else notices — that you're burning out?" },
    { id: "r04", axis: "reflection", contextTag: "solo", format: "choice", question: "When you procrastinate, it's usually because:", options: ["Task feels vague/overwhelming", "Worried it won't turn out great", "Just genuinely bored by it", "Waiting for deadline adrenaline"] },
    { id: "r06", axis: "reflection", contextTag: "stress", format: "text", question: "What makes you calm down reliably when your head is racing?" },
    { id: "r08", axis: "reflection", contextTag: "values", format: "text", question: "What's a contradiction inside your own personality that you've accepted?" },
    { id: "r12", axis: "reflection", contextTag: "values", format: "text", question: "What feels non-negotiably 'you' — the thing you'd never want an AI clone to flatten out?" },
  ];

  function isHoldoutPrompt(personaId, promptId) {
    const key = `${personaId}|${promptId}`;
    let hash = 2166136261 >>> 0;
    for (let i = 0; i < key.length; i++) {
      hash = Math.imul(hash ^ key.charCodeAt(i), 16777619) >>> 0;
    }
    return (hash % 20) < 3;
  }

  function axisCounts(responses) {
    const counts = {};
    AXES.forEach((a) => (counts[a.id] = 0));
    responses.forEach((r) => {
      if (Object.hasOwn(counts, r.axis)) counts[r.axis]++;
    });
    return counts;
  }

  function pickBalancedDeck(responses, skippedIds, count) {
    const answered = new Set(responses.map((r) => r.promptId));
    let pool = PROMPTS.filter((p) => !answered.has(p.id) && !skippedIds.has(p.id));
    if (!pool.length) pool = PROMPTS.filter((p) => !answered.has(p.id));
    if (!pool.length) pool = PROMPTS.slice();

    const counts = axisCounts(responses);
    const chosen = [];
    const remaining = pool.slice();
    while (chosen.length < count && remaining.length > 0) {
      let minCount = Infinity;
      remaining.forEach((p) => {
        if ((counts[p.axis] || 0) < minCount) minCount = counts[p.axis] || 0;
      });
      const cands = remaining.filter((p) => (counts[p.axis] || 0) === minCount);
      const wantQuick = chosen.length % 2 === 1;
      const rhythm = cands.filter((p) => (wantQuick ? p.format !== "text" : p.format === "text"));
      const src = rhythm.length ? rhythm : cands;
      const pick = src[Math.floor(Math.random() * src.length)];
      chosen.push(pick);
      remaining.splice(remaining.indexOf(pick), 1);
      counts[pick.axis] = (counts[pick.axis] || 0) + 1;
    }
    return chosen;
  }

  window.MichaelPrompts = { AXES, PROMPTS, isHoldoutPrompt, axisCounts, pickBalancedDeck };
})();
