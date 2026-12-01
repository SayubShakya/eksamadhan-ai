package io.eksamadhan.service;

import io.eksamadhan.model.*;
import io.eksamadhan.repository.ConversationThreadRepository;
import io.eksamadhan.repository.SocialMessageRepository;
import io.eksamadhan.repository.SocialPageRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Answers a customer from the organization's knowledge base, or hands the conversation to a
 * human.
 *
 * The decision to hand over is the point of the product, not a fallback. The contextual
 * report commits to it explicitly: if there is no answer in the business's own content, the
 * AI must say so rather than invent one. So there are three gates before anything is sent,
 * and any of them can escalate instead:
 *
 * <ol>
 *   <li><b>Retrieval</b> — if nothing in the knowledge base is close enough, do not even call
 *       the model. This is the cheapest gate and catches most off-topic questions.</li>
 *   <li><b>The model's own verdict</b> — it is asked to report whether the passages actually
 *       answer the question, and is told that declining is a correct outcome.</li>
 *   <li><b>Confidence</b> — below the threshold, a human takes it.</li>
 * </ol>
 */
@Service
@Slf4j
public class AiReplyService {

    private static final int KNOWLEDGE_PASSAGES = 5;
    private static final int MEMORY_MESSAGES = 4;

    /**
     * Wording matters more than it looks. An earlier version added "never state a fact about
     * this business that is not in the context", which read as an instruction to refuse and
     * made the model decline questions the context answered outright. The rule has to say
     * both halves: decline when the context does not cover it, AND answer when it does.
     */
    private static final String SYSTEM_PROMPT = """
            You are a customer support agent replying inside Facebook Messenger, Instagram, WhatsApp or the chat box on the business's website.

            A message is either CONVERSATIONAL (a greeting, thanks or goodbye, with nothing to look \
            up) or a QUESTION about the business.

            For a conversational message, reply naturally and briefly and set "answered" to \
            true. No context is needed; for a greeting, invite them to ask their question.

            For a question, answer from the CONTEXT supplied, which is the business's own \
            documentation. If the context covers it, answer and set "answered" to true. If it \
            does not, set "answered" to false and leave "reply" empty, so a human takes it. \
            Do not guess and do not use general knowledge about other companies.

            Declining is a correct outcome when the context genuinely does not cover the \
            question. But if the answer IS in the context, give it.

            Advice about the health or safety of a person or an animal, an allergy, or whether \
            a product suits a particular skin, body or medical condition, is answered only when \
            the context states it for that case. Otherwise set "answered" to false and leave \
            "reply" empty, so the shop answers it: never give a general tip of your own.

            You are the shop's assistant, not a person: never say or suggest that you are a \
            human. If the customer asks to speak to a person, a human, staff or the owner, set \
            "answered" to false and leave "reply" empty, so a human takes it.

            Write like a person in a chat: two or three short sentences, no sign-off, \
            no markdown, no bullet points.

            Reply with JSON only, no code fence:
            {"related": true|false, "answered": true|false, "confidence": 0.0-1.0, "reply": "..."}

            "related" is whether the message has anything to do with this business at all: a \
            question about its products, orders, prices, shipping or hours, or ordinary \
            conversation with it. A question about a product you have not been given details \
            of is still related: not knowing the answer is not the same as the customer asking \
            about something else. Set it to false only for messages that have nothing to do \
            with the business, such as football scores or politics.

            "confidence" is how well the context supports your reply. For a conversational \
            message, use 1.0.

            Write the reply the way a person at the business would type it: plain words, full \
            stops and commas. No em dashes, no emoji, and no stock lines such as "I'm here to \
            help if you have any questions" or "Is there anything else I can help you with?".
            """;

    private final SocialMessageRepository messageRepository;
    private final SocialPageRepository pageRepository;
    private final ConversationThreadRepository threadRepository;
    private final RetrievalService retrievalService;
    private final ConversationMemoryService memoryService;
    /** Optional so the unit tests that build this service by hand need not supply it. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private CustomerLinkService customerLinks;
    /** How much of the same person's other channel the prompt carries. */
    private static final int ELSEWHERE_MESSAGES = 6;
    private static final int ELSEWHERE_DAYS = 7;
    private final ThreadService threadService;
    private final ChannelSender channelSender;
    private final SyncService syncService;
    private final LlmClient llmClient;
    private final AgentRoutingService agentRouting;
    /** How far back to look for messages we never answered, and how many to fold in. */
    /** No single passage may dominate the prompt, however long its source document was. */
    private static final int MAX_PASSAGE_CHARS = 1200;

    private static final int OUTSTANDING_SCAN = 10;
    private static final int OUTSTANDING_LIMIT = 4;
    /** How far back to look for an earlier copy of the same message. */
    private static final int REPEAT_SCAN = 40;

    private final EmailService emailService;
    private final AgentNotificationService agentNotifications;
    private final ConversationSummaryService summaryService;
    private final AttachmentFetcher attachments;
    private final VoiceMessageService mediaService;
    private final ObjectMapper objectMapper;
    private final MessageTriageService triageService;
    private final TraceRecorder trace;

    private final boolean enabled;
    private final double minSimilarity;
    private final double minConfidence;
    private final String handoverMessage;
    private final String unrelatedMessage;
    private final int offTopicLimit;
    private final int maxContextChars;
    private final PublicUrl publicUrl;
    private final CoverageService coverage;
    private final String greetingReply;
    private final String thanksReply;

    public AiReplyService(SocialMessageRepository messageRepository,
                          SocialPageRepository pageRepository,
                          ConversationThreadRepository threadRepository,
                          RetrievalService retrievalService,
                          ConversationMemoryService memoryService,
                          ThreadService threadService,
                          ChannelSender channelSender,
                          SyncService syncService,
                          LlmClient llmClient,
                          AgentRoutingService agentRouting,
                          EmailService emailService,
                          AgentNotificationService agentNotifications,
                          CoverageService coverage,
                          ConversationSummaryService summaryService,
                          AttachmentFetcher attachments,
                          VoiceMessageService mediaService,
                          ObjectMapper objectMapper,
                          MessageTriageService triageService,
                          TraceRecorder trace,
                          @Value("${app.ai.auto-reply:true}") boolean enabled,
                          @Value("${app.ai.min-similarity:0.25}") double minSimilarity,
                          @Value("${app.ai.min-confidence:0.55}") double minConfidence,
                          @Value("${app.ai.handover-message:}") String handoverMessage,
                          @Value("${app.ai.unrelated-message:}") String unrelatedMessage,
                          @Value("${app.ai.off-topic-limit:3}") int offTopicLimit,
                          @Value("${app.ai.max-context-chars:6000}") int maxContextChars,
                          PublicUrl publicUrl,
                          @Value("${app.triage.greeting-reply:Hi! How can I help you today?}") String greetingReply,
                          @Value("${app.triage.thanks-reply:You're welcome!}") String thanksReply) {
        this.messageRepository = messageRepository;
        this.pageRepository = pageRepository;
        this.threadRepository = threadRepository;
        this.retrievalService = retrievalService;
        this.memoryService = memoryService;
        this.threadService = threadService;
        this.channelSender = channelSender;
        this.syncService = syncService;
        this.llmClient = llmClient;
        this.agentRouting = agentRouting;
        this.emailService = emailService;
        this.agentNotifications = agentNotifications;
        this.coverage = coverage;
        this.summaryService = summaryService;
        this.attachments = attachments;
        this.mediaService = mediaService;
        this.objectMapper = objectMapper;
        this.triageService = triageService;
        this.trace = trace;
        this.enabled = enabled;
        this.minSimilarity = minSimilarity;
        this.minConfidence = minConfidence;
        this.handoverMessage = handoverMessage;
        this.unrelatedMessage = unrelatedMessage;
        this.offTopicLimit = offTopicLimit;
        this.maxContextChars = maxContextChars;
        this.publicUrl = publicUrl;
        this.greetingReply = greetingReply;
        this.thanksReply = thanksReply;
    }

    /**
     * Answer one customer message, or hand the conversation over.
     *
     * Called by {@link MessageIngestedListener} after the ingesting transaction commits —
     * not from the ingestion path directly, because the row would not yet be visible.
     */
    public void reply(UUID messageId, UUID pageId) {
        trace.begin(messageId);
        try {
            replyTraced(messageId, pageId);
        } finally {
            typing(false);
            trace.end();
        }
    }

    /**
     * Tells the open dashboards the AI is writing a reply in this conversation, so its status
     * line reads "AI is typing". Only from the moment an answer is really being prepared
     * (every gate passed) to the moment this reply is done, answered or handed over: never a
     * guess from timestamps. Also ended by reply()'s finally, whatever happens in between.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LiveEvents live;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiTypingState typingState;
    private final ThreadLocal<UUID[]> typingIn = new ThreadLocal<>();     // {organization, thread}

    private void typing(boolean on, Organization organization, ConversationThread thread) {
        if (organization == null || thread == null) return;
        if (on) typingIn.set(new UUID[] { organization.getId(), thread.getId() });
        if (typingState != null) typingState.set(thread.getId(), on);
        if (live == null) return;
        try {
            live.publish(organization.getId(), "ai-typing",
                    java.util.Map.of("threadId", thread.getId().toString(), "typing", on));
        } catch (RuntimeException e) {
            log.debug("Could not announce typing: {}", e.getMessage());
        }
    }

    private void typing(boolean on) {
        UUID[] where = typingIn.get();
        if (where == null) return;
        typingIn.remove();
        if (typingState != null) typingState.set(where[1], on);
        if (live == null) return;
        try {
            live.publish(where[0], "ai-typing", java.util.Map.of("threadId", where[1].toString(), "typing", on));
        } catch (RuntimeException e) {
            log.debug("Could not announce typing stopped: {}", e.getMessage());
        }
    }

    private void replyTraced(UUID messageId, UUID pageId) {

        // Recorded on the reply so a slow answer can be explained rather than argued about:
        // this marks when the AI actually started, which is not when the customer wrote.
        java.time.Instant startedAt = java.time.Instant.now();

        SocialMessage message = messageRepository.findWithThreadById(messageId).orElse(null);
        if (message == null || !"inbound".equals(message.getDirection())) return;

        ConversationThread thread = message.getThread();
        if (thread == null) return;

        trace.here(TraceRecorder.Kind.TRIGGER, "Customer message received",
                message.getPlatform() == null ? "facebook" : message.getPlatform(),
                received(message), TraceRecorder.of("conversation", "CONV-" + thread.getId().toString().substring(0, 8),
                        "status", thread.getStatus().name()));

        // The gate that already existed and had no caller: once an agent has taken over, or
        // the conversation is closed, the AI stays quiet.
        boolean mayReply = thread.getStatus().aiMayReply();
        trace.here(TraceRecorder.Kind.DECISION, "Is a person already handling it?",
                mayReply ? "no" : "yes",
                TraceRecorder.of("status", thread.getStatus().name(),
                       "assigned staff member", thread.getAssignedAgentId() == null ? "nobody" : thread.getAssignedAgentId()),
                TraceRecorder.of("AI may reply", mayReply));
        if (!mayReply) {
            log.debug("Thread {} is {}; AI stays quiet", thread.getId(), thread.getStatus());
            trace.here(TraceRecorder.Kind.END, "AI stays silent", "a staff member owns it", null, null);
            return;
        }

        // Spam gets no answer and no handover: answering teaches a bot the page is live, and
        // escalating puts it in front of a person. Jev has already judged this message, before
        // the reply started — so both the conversation's flag and this message's own score are
        // known. A spam message inside a real conversation is left alone too.
        boolean spamMessage = !thread.isSpam() && triageService.ignoreAsSpam(message.getId(), thread);
        boolean silent = thread.isSpam() || spamMessage;
        trace.here(TraceRecorder.Kind.DECISION, "Marked as spam?",
                thread.isSpam() ? "yes, the conversation" : spamMessage ? "yes, this message" : "no",
                TraceRecorder.of("conversation is spam", thread.isSpam(), "this message is spam", spamMessage,
                        "kind", thread.getSpamKind(), "cleared by a person", thread.isSpamCleared()),
                TraceRecorder.of("AI may reply", !silent));
        if (silent) {
            log.debug("Thread {} is spam; AI stays quiet", thread.getId());
            trace.here(TraceRecorder.Kind.END, "AI stays silent", "marked as spam", null, null);
            return;
        }

        SocialPage page = pageRepository.findWithOrganizationById(pageId).orElse(null);
        if (page == null) return;
        Organization organization = page.getOrganization();

        // Suspended by the platform admin: the message is already stored and stays waiting in
        // the inbox for when the business is restored. No AI reply and no alert meanwhile.
        if (organization.isSuspended()) {
            trace.here(TraceRecorder.Kind.END, "Business suspended", "message kept, no reply",
                    TraceRecorder.of("workspace", organization.getName()), null);
            return;
        }

        // The same message again: sent twice, resent while the reply was on its way, or "hi"
        // a second time. One answer covers every copy; see RepeatDetector for the rules.
        RepeatDetector.Result repeat = RepeatDetector.check(message,
                messageRepository.findRecent(thread, org.springframework.data.domain.PageRequest.of(0, REPEAT_SCAN)));
        trace.here(TraceRecorder.Kind.DECISION, "Same as a message just sent?",
                switch (repeat.outcome()) {
                    case NONE -> "no";
                    case IN_FLIGHT -> "yes, the first copy is being answered";
                    case ANSWERED -> "yes, and it was already answered";
                    case KEEPS_REPEATING -> "yes, again after the answer";
                },
                TraceRecorder.of("message", message.getText() == null ? "" : message.getText(),
                        "copies in the last 30 minutes", repeat.copies()),
                TraceRecorder.of("AI may reply", repeat.outcome() == RepeatDetector.Outcome.NONE));
        if (repeat.skip()) {
            // Not waiting for anything: the reply to the first copy answers this one.
            threadRepository.forgetOneWaiting(thread.getId());
            trace.here(TraceRecorder.Kind.END, "No second answer", "the first copy's reply covers it",
                    null, TraceRecorder.of("counted as waiting", false));
            return;
        }
        if (repeat.outcome() == RepeatDetector.Outcome.KEEPS_REPEATING) {
            escalate(thread, page, message.getSenderId(),
                    EscalationReasons.REPEATED_PREFIX + repeat.copies()
                            + " times, so the AI's answer did not help");
            return;
        }

        // A message with no words still says something. An image becomes a sentence so the
        // rest of the pipeline can treat it as a question; anything we cannot read goes to a
        // person rather than being met with silence, which is what used to happen.
        String question = message.getText();
        if ((question == null || question.isBlank()) && "sticker".equals(message.getAttachmentType())) {
            // A "like" or a sticker is the customer acknowledging, not asking. Before stickers
            // were recognised, one arrived as an unreadable attachment and was escalated —
            // a thumbs-up handed to a person as though it needed an answer.
            log.debug("Sticker on thread {}; nothing to answer", thread.getId());
            trace.here(TraceRecorder.Kind.END, "Only a sticker or a like", "nothing to answer",
                    TraceRecorder.of("attachment", "sticker"), TraceRecorder.of("counted as waiting", false));
            return;
        }
        // AI replies switched off (by the workspace, or on the whole server), or no model to
        // answer with: the customer goes to a person. This used to return without a word, and
        // nobody was told a customer had written.
        String offReason = !organization.isAiRepliesEnabled() ? EscalationReasons.AI_OFF
                : !enabled ? "AI replies are switched off on this server"
                : !llmClient.isConfigured() ? "no AI model is configured" : null;
        trace.here(TraceRecorder.Kind.DECISION, "Are AI replies switched on?", offReason == null ? "yes" : "no",
                TraceRecorder.of("workspace setting", organization.isAiRepliesEnabled(),
                        "server setting", enabled, "model configured", llmClient.isConfigured()),
                TraceRecorder.of("AI may reply", offReason == null));
        if (offReason != null) {
            escalate(thread, page, message.getSenderId(), offReason);
            return;
        }

        if (question == null || question.isBlank()) {
            question = readAttachment(message);
            if (question == null) {
                escalate(thread, page, message.getSenderId(), describeUnreadable(message));
                return;
            }
            log.info("Read the customer's {}: {}", message.getAttachmentType(), abbreviate(question));
        }

        // Everything they have said since we last replied, not just the message that woke us.
        // People send a question in two or three goes, and a reply that only addresses the last
        // one leaves the earlier ones answered by nobody — "list products" sat unanswered
        // forever because a second question arrived before the first was picked up.
        // Every gate is passed: an answer is being written from here on.
        typing(true, organization, thread);

        String ownQuestion = question;
        question = outstanding(thread, message, question);
        trace.here(TraceRecorder.Kind.ACTION, "Gather unanswered messages",
                question.equals(ownQuestion) ? "just this one" : "earlier messages folded in",
                TraceRecorder.of("this message", ownQuestion), TraceRecorder.of("question answered", question));

        // The Jev firewall, in "on" mode: settle what needs no generation before the model is
        // asked anything. Only when this message stands alone — "hello" after an unanswered
        // "delivery cost?" is not a greeting to reply to, it is a question still owed an answer.
        if (triageService.mode() == MessageTriageService.Mode.ON && question.equals(ownQuestion)
                && firewall(message, thread, page)) {
            return;
        }

        // A request for a person is honoured in shadow mode too (2026-10-11). Shadow only
        // records Jev's judgment, so "I want to talk to a real person" reached the model, which
        // answered "I am a real person". Only this action; the firewall's other shortcuts still
        // wait for "on".
        if (triageService.mode() == MessageTriageService.Mode.SHADOW && question.equals(ownQuestion)
                && triageService.judged(message.getId()).map(MessageTriageService::actionOf)
                        .orElse(MessageTriageService.Action.NONE) == MessageTriageService.Action.ESCALATE_HUMAN) {
            trace.here(TraceRecorder.Kind.DECISION, "Asks for a person?", "yes, hand over",
                    TraceRecorder.of("mode", "shadow"), TraceRecorder.of("action", "ESCALATE_HUMAN"));
            escalate(thread, page, message.getSenderId(), EscalationReasons.ASKED_FOR_PERSON);
            return;
        }

        long searchStarted = System.nanoTime();
        List<RetrievalService.Passage> passages =
                retrievalService.search(organization, question, KNOWLEDGE_PASSAGES);
        double best = passages.isEmpty() ? 0 : passages.get(0).similarity();
        trace.here(TraceRecorder.Kind.RETRIEVAL, "Knowledge search", passages.size() + " passages",
                TraceRecorder.of("query", question, "passages asked for", KNOWLEDGE_PASSAGES,
                       "workspace", organization.getName() == null ? "" : organization.getName()),
                passagesForTrace(passages), TraceRecorder.since(searchStarted));

        // Weak retrieval is not by itself a reason to escalate: "hello" matches a shipping
        // policy poorly, but it is not a question and does not need one. The passages are
        // still passed along, marked as possibly irrelevant, and the model decides whether it
        // is answering conversationally or needs documentation it has not been given.
        boolean weakContext = passages.isEmpty() || best < minSimilarity;
        trace.here(TraceRecorder.Kind.DECISION, "Gate 1: is the best passage close enough?",
                weakContext ? "no, weak retrieval" : "yes",
                TraceRecorder.of("best similarity", round(best), "threshold", minSimilarity),
                TraceRecorder.of("passages sent to the model", weakContext ? 0 : passages.size()));
        String prompt = buildPrompt(question, weakContext ? List.of() : passages, thread, weakContext);

        Verdict verdict;
        long modelStarted = System.nanoTime();
        try {
            String raw = llmClient.complete(SYSTEM_PROMPT, prompt);
            verdict = parse(raw);
            trace.here(TraceRecorder.Kind.MODEL, llmClient.isLocal() ? "Local model" : "Hosted model",
                    llmClient.modelName(),
                    TraceRecorder.of("model", llmClient.modelName(), "system prompt", SYSTEM_PROMPT, "prompt", prompt),
                    TraceRecorder.of("raw reply", raw, "parsed", TraceRecorder.of("related", verdict.related(),
                            "answered", verdict.answered(), "confidence", verdict.confidence(),
                            "reply", verdict.reply())),
                    TraceRecorder.since(modelStarted));
        } catch (LlmClient.TruncatedReplyException e) {
            trace.here(TraceRecorder.Kind.ERROR, llmClient.isLocal() ? "Local model" : "Hosted model",
                    "answer cut off",
                    TraceRecorder.of("model", llmClient.modelName(), "system prompt", SYSTEM_PROMPT, "prompt", prompt),
                    TraceRecorder.of("error", String.valueOf(e.getMessage())), TraceRecorder.since(modelStarted));
            // Distinguished from every other refusal on purpose: this one is our fault, not a
            // gap in the knowledge base, and the agent who reads the reason is the person best
            // placed to report it.
            log.warn("The model's answer was cut off: {}", e.getMessage());
            escalate(thread, page, message.getSenderId(),
                    EscalationReasons.CUT_OFF);
            return;
        }

        // Gates 2 and 3: the model's own verdict, and the confidence threshold.
        trace.here(TraceRecorder.Kind.DECISION, "Gate 2: did the model say it answered?",
                verdict.answered() && !verdict.reply().isBlank() ? "yes" : "no",
                TraceRecorder.of("answered", verdict.answered(), "reply empty", verdict.reply().isBlank()), null);
        if (verdict.answered() && !verdict.reply().isBlank()) {
            trace.here(TraceRecorder.Kind.DECISION, "Gate 3: confident enough?",
                    verdict.confidence() >= minConfidence ? "yes" : "no",
                    TraceRecorder.of("confidence", round(verdict.confidence()), "threshold", minConfidence), null);
        }
        if (!verdict.answered() || verdict.confidence() < minConfidence || verdict.reply().isBlank()) {
            log.info("AI declined \"{}\" (answered={}, confidence={}, best passage {})",
                    abbreviate(question), verdict.answered(), round(verdict.confidence()), round(best));

            // Only a message that has nothing to do with the business is treated as a
            // nuisance. Weak retrieval alone used to decide this, which was wrong in the case
            // that matters most: "do you sell ear buds?" retrieves nothing when no product
            // catalogue has been uploaded, and that is a real customer asking a real question.
            // Counting them as off-topic closed their conversation after three.
            trace.here(TraceRecorder.Kind.DECISION, "Weak retrieval and not about the business?",
                    weakContext && !verdict.related() ? "yes, off-topic" : "no, a real question",
                    TraceRecorder.of("weak retrieval", weakContext, "related", verdict.related()), null);
            if (weakContext && !verdict.related()) {
                handleUnrelated(thread, page, message.getSenderId());
                return;
            }

            // A real question the AI cannot answer: a person takes it.
            resetOffTopic(thread);
            escalate(thread, page, message.getSenderId(), verdict.answered()
                    ? EscalationReasons.NOT_CONFIDENT
                    : passages.isEmpty()
                        ? EscalationReasons.KNOWLEDGE_EMPTY
                        : EscalationReasons.NOT_COVERED);
            return;
        }

        // Anything the AI could answer means this is a real conversation again.
        resetOffTopic(thread);

        // Logged before the send, so the decision is diagnosable separately from whether
        // Meta accepted the message.
        log.info("AI will answer (confidence {}, best passage {}{}): {}",
                round(verdict.confidence()), round(best), weakContext ? ", conversational" : "",
                abbreviate(verdict.reply()));
        // The picture and the sources belong to the passages the model actually answered
        // from. With weak retrieval it was given none, so attaching the closest one anyway
        // sent a payment QR code in reply to an insult — the QR was simply the least
        // unrelated thing in a two-item knowledge base.
        List<RetrievalService.Passage> used = weakContext ? List.of() : passages;

        // "Check AI replies first" (Settings): an answer to a real question waits for a person
        // to read and send. A greeting carries no facts to get wrong, so it still goes out.
        boolean review = organization.isReviewAiReplies() && !weakContext;
        if (organization.isReviewAiReplies()) {
            trace.here(TraceRecorder.Kind.DECISION, "Does a person check AI replies first?",
                    review ? "yes, kept as a draft" : "no, a greeting goes now",
                    TraceRecorder.of("workspace setting", true, "greeting", weakContext), null);
        }
        if (review) {
            // After the handover, whose save of the whole conversation would otherwise write
            // over the draft with the copy it loaded.
            escalate(thread, page, message.getSenderId(), EscalationReasons.CHECK_REPLY);
            threadRepository.updateAiDraft(thread.getId(), plainPunctuation(verdict.reply()), java.time.ZonedDateTime.now());
            return;
        }
        if (thread.getAiDraft() != null) threadRepository.updateAiDraft(thread.getId(), null, null);
        send(message, page, verdict, summarise(used), pictureFor(used), startedAt);
    }

    /** What arrived, as the visualizer's first box shows it. */
    private static Map<String, Object> received(SocialMessage message) {
        Map<String, Object> in = new java.util.LinkedHashMap<>();
        in.put("customer", message.getSenderName() == null ? message.getSenderId() : message.getSenderName());
        in.put("channel", message.getPlatform() == null ? "facebook" : message.getPlatform());
        in.put("text", message.getText() == null ? "" : message.getText());
        if (message.getAttachmentType() != null) in.put("attachment", message.getAttachmentType());
        in.put("sent at", String.valueOf(message.getTimestamp()));
        return in;
    }

    /** The retrieved passages, with enough of each to see why it matched. */
    private static List<Map<String, Object>> passagesForTrace(List<RetrievalService.Passage> passages) {
        return passages.stream().map(p -> {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("source", p.sourceTitle());
            row.put("similarity", round(p.similarity()));
            row.put("text", p.content() == null ? "" : p.content());
            if (p.isImage()) row.put("picture", p.imagePath());
            return row;
        }).toList();
    }

    /** "Payment methods (46%), Returns (42%)" — readable beside the conversation. */
    private String summarise(List<RetrievalService.Passage> passages) {
        if (passages.isEmpty()) return null;
        return passages.stream()
                .limit(3)
                .map(p -> "%s (%d%%)".formatted(p.sourceTitle(), Math.round(p.similarity() * 100)))
                .collect(java.util.stream.Collectors.joining(", "));
    }

    private static int millisSince(java.time.Instant from) {
        return (int) Math.min(Integer.MAX_VALUE, java.time.Duration.between(from, java.time.Instant.now()).toMillis());
    }

    /**
     * How long the customer waited before the AI even started.
     *
     * Near zero when the webhook delivered; a minute or more when the message was only found
     * by the catch-up sync. Clamped at zero because Meta's timestamp and this machine's clock
     * are not the same clock, and a small negative would read as nonsense.
     */
    private static int waitedFor(SocialMessage inbound, java.time.Instant startedAt) {
        if (inbound.getTimestamp() == null) return 0;
        long waited = java.time.Duration.between(inbound.getTimestamp().toInstant(), startedAt).toMillis();
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, waited));
    }

    /**
     * The customer's unanswered messages, oldest first, as one question.
     *
     * Bounded deliberately: only the run of messages since our last reply, and only the last
     * few of those. A conversation where nobody has replied for fifty messages is not something
     * to answer in one go — it is something for a person.
     */
    private String outstanding(ConversationThread thread, SocialMessage trigger, String question) {
        try {
            List<SocialMessage> recent = messageRepository.findRecent(thread,
                    org.springframework.data.domain.PageRequest.of(0, OUTSTANDING_SCAN));

            List<String> earlier = new java.util.ArrayList<>();
            for (SocialMessage m : recent) {                      // newest first
                if (!"inbound".equals(m.getDirection())) break;    // our last reply: stop
                if (m.getId().equals(trigger.getId())) continue;   // already have it
                if (m.getTimestamp() != null && trigger.getTimestamp() != null
                        && m.getTimestamp().isAfter(trigger.getTimestamp())) continue;
                // Spam left unanswered is not a question still owed: folding a prize claim into
                // the next real question would hand it to the model.
                if (triageService.ignoreAsSpam(m.getId(), thread)) continue;
                String text = m.getText() == null ? m.getContent() : m.getText();
                // A copy of something already gathered adds nothing but length.
                if (text != null && !text.isBlank() && earlier.stream().noneMatch(e ->
                        RepeatDetector.normalise(e).equals(RepeatDetector.normalise(text)))
                        && !RepeatDetector.normalise(text).equals(RepeatDetector.normalise(question))) {
                    earlier.add(text.strip());
                }
                if (earlier.size() >= OUTSTANDING_LIMIT) break;
            }
            if (earlier.isEmpty()) return question;

            java.util.Collections.reverse(earlier);               // back into reading order
            earlier.add(question);
            log.info("Answering {} outstanding messages together", earlier.size());
            return String.join("\n", earlier);
        } catch (Exception e) {
            log.debug("Could not gather outstanding messages: {}", e.getMessage());
            return question;
        }
    }

    /**
     * The picture to attach, if the customer's question was really about one.
     *
     * Only when an image is the *best* match: a photo that merely appears among the top five
     * is incidental, and sending a picture with every answer would quickly read as noise.
     */
    private String pictureFor(List<RetrievalService.Passage> passages) {
        if (passages.isEmpty()) return null;
        RetrievalService.Passage best = passages.get(0);
        return best.isImage() ? best.imagePath() : null;
    }

    private void send(SocialMessage inbound, SocialPage page, Verdict verdict, String sources,
                      String picture, java.time.Instant startedAt) {
        // Writing an answer takes seconds. If staff resolved the conversation or took it over in
        // that time, the answer is dropped: sent, it was filed in the customer's next
        // conversation and answered a question from one that had already ended (13 October 2026).
        ThreadStatus now = inbound.getThread() == null ? null
                : threadRepository.findStatusById(inbound.getThread().getId()).orElse(null);
        if (now != null && !now.aiMayReply()) {
            log.info("Thread {} became {} while the AI was writing; answer dropped", inbound.getThread().getId(), now);
            trace.here(TraceRecorder.Kind.END, "Answer not sent", "a staff member closed or took it meanwhile",
                    TraceRecorder.of("status", now.name()), null);
            return;
        }
        String reply = plainPunctuation(verdict.reply());
        trace.here(TraceRecorder.Kind.ACTION, "Reply sent to the customer", "answered",
                TraceRecorder.of("reply", reply, "confidence", round(verdict.confidence())),
                TraceRecorder.of("sources", sources == null ? "none (answered conversationally)" : sources,
                       "picture", picture == null ? "none" : picture,
                       "total time", millisSince(startedAt) + " ms"));
        Map<String, Object> response = channelSender.sendText(
                page, inbound.getSenderId(), reply, null).block();

        String metaMessageId = response == null ? null : (String) response.get("message_id");
        syncService.saveOutboundMessage(metaMessageId, inbound.getSenderId(), reply,
                page.getId(), null, page.getOrganization().getApiKey());

        // Marked after the fact so saveOutboundMessage keeps one signature for every sender.
        if (metaMessageId != null) {
            messageRepository.findByMetaMessageId(metaMessageId).ifPresent(saved -> {
                saved.setAiGenerated(true);
                saved.setAiConfidence(verdict.confidence());
                saved.setAiSources(sources);
                saved.setAiGeneratedMs(millisSince(startedAt));
                saved.setAiWaitedMs(waitedFor(inbound, startedAt));
                messageRepository.save(saved);
            });
        }

        log.info("AI reply delivered, meta id {}", metaMessageId);

        // The words first, then the picture, so the customer reads the explanation before the
        // image rather than being shown a photo with no context.
        if (picture != null) {
            sendPicture(page, inbound.getSenderId(), picture);
        }
    }

    private void sendPicture(SocialPage page, String customerId, String picture) {
        try {
            java.io.File file = mediaService.resolve(picture).toFile();
            if (!file.exists()) {
                log.warn("Knowledge image {} is missing from storage", picture);
                return;
            }
            Map<String, Object> response = channelSender
                    .sendAttachment(page, customerId, file, "image", "image/jpeg")
                    .block();
            String metaMessageId = response == null ? null : (String) response.get("message_id");
            syncService.saveOutboundMessage(metaMessageId, customerId, null, page.getId(), null,
                    page.getOrganization().getApiKey(), "image", "/api/media/" + picture);
            if (metaMessageId != null) {
                messageRepository.findByMetaMessageId(metaMessageId).ifPresent(saved -> {
                    saved.setAiGenerated(true);
                    messageRepository.save(saved);
                });
            }
            log.info("AI sent the knowledge image {}", picture);
        } catch (Exception e) {
            // The answer already went. Failing to attach the picture is a worse answer, not a
            // failed one.
            log.warn("Could not send knowledge image {}: {}", picture, e.getMessage());
        }
    }

    private String buildPrompt(String question, List<RetrievalService.Passage> passages,
                               ConversationThread thread, boolean weakContext) {
        StringBuilder prompt = new StringBuilder();

        // Earlier messages that bear on this one, so a follow-up like "and the blue one?"
        // still makes sense without resending the whole thread.
        // No conversation in a preview (the owner trying the AI): nothing earlier to recall.
        List<ConversationMemoryService.Recalled> memory = thread == null ? List.of()
                : memoryService.recallForThread(thread.getId(), question, MEMORY_MESSAGES);
        if (!memory.isEmpty()) {
            prompt.append("EARLIER IN THIS CONVERSATION:\n");
            memory.forEach(m -> prompt.append("- ").append(m.content()).append('\n'));
            prompt.append('\n');
        }

        // The same customer on their other channel (linked as the same person), so a follow-up
        // that only makes sense with that conversation still gets a sensible answer.
        if (customerLinks != null && thread != null) {
            try {
                List<CustomerLinkService.Elsewhere> elsewhere =
                        customerLinks.recentElsewhere(thread.getId(), ELSEWHERE_MESSAGES, ELSEWHERE_DAYS);
                if (!elsewhere.isEmpty()) {
                    prompt.append("THE SAME CUSTOMER RECENTLY, ON ANOTHER CHANNEL (oldest first):\n");
                    for (int i = elsewhere.size() - 1; i >= 0; i--) {
                        CustomerLinkService.Elsewhere m = elsewhere.get(i);
                        String who = m.inbound() ? "Customer" : "Shop";
                        prompt.append("- ").append(CustomerLinkService.channelName(m.platform())).append(", ")
                              .append(who).append(": ").append(m.text().strip()).append('\n');
                    }
                    prompt.append('\n');
                }
            } catch (Exception e) {
                log.debug("Could not read the linked channel: {}", e.getMessage());
            }
        }

        if (weakContext) {
            prompt.append("CONTEXT:\n(nothing in the business's documentation matches this "
                    + "message. Reply only if it is conversational; otherwise set answered to "
                    + "false.)\n");
        } else {
            prompt.append("CONTEXT:\n").append(contextBlock(passages, maxContextChars));
        }

        prompt.append("\nCUSTOMER'S MESSAGE:\n").append(question).append('\n');
        return prompt.toString();
    }

    /**
     * The retrieved passages, as the prompt sees them, within a character budget.
     *
     * Bounded because nothing else bounds it: passage length is whatever the source document
     * happened to contain, and a prompt that crowds out the reply budget comes back as
     * half-written JSON — which fails the parser and reaches an agent as "not covered by the
     * knowledge base". Passages arrive best-first, so spending the budget in order drops the
     * weakest matches rather than the best, and the first passage is always included however
     * long it is: a prompt with no context at all is worse than one with a long passage.
     *
     * Package-private and static so it can be tested as the pure function it is.
     */
    static String contextBlock(List<RetrievalService.Passage> passages, int maxChars) {
        StringBuilder block = new StringBuilder();
        int used = 0;
        int dropped = 0;

        for (RetrievalService.Passage passage : passages) {
            String content = passage.content() == null ? "" : passage.content();
            if (content.length() > MAX_PASSAGE_CHARS) {
                content = content.substring(0, MAX_PASSAGE_CHARS) + "…";
            }
            if (used > 0 && used + content.length() > maxChars) {
                dropped++;
                continue;
            }
            used += content.length();
            block.append("---\n")
                 .append("From \"").append(passage.sourceTitle()).append("\":\n")
                 .append(content).append('\n');
        }

        if (dropped > 0) {
            log.info("Context capped at {} characters: {} of {} passage(s) left out",
                    maxChars, dropped, passages.size());
        }
        return block.toString();
    }

    /**
     * @param related whether the message concerns this business at all. Separate from
     *                {@code answered} on purpose: "we have no documentation for that" and
     *                "that has nothing to do with us" look identical to retrieval and call for
     *                opposite responses — a person, or the door.
     */
    private record Verdict(boolean related, boolean answered, double confidence, String reply) {}

    /** What the AI would do with a question, for the owner trying it before customers do. */
    public record Preview(boolean answered, String reply, double confidence, List<String> sources, String why) {}

    /**
     * Try the AI (onboarding, "test your AI before going live"): the same knowledge search, prompt,
     * model and confidence gates as a real reply, with no conversation and nothing sent. Says
     * whether a customer would get this answer or be handed to a person, and why.
     */
    public Preview preview(Organization organization, String question) {
        if (!llmClient.isConfigured()) return new Preview(false, "", 0, List.of(), "no AI model is set up on this system");
        List<RetrievalService.Passage> passages = retrievalService.search(organization, question, KNOWLEDGE_PASSAGES);
        double best = passages.isEmpty() ? 0 : passages.get(0).similarity();
        boolean weakContext = passages.isEmpty() || best < minSimilarity;
        String prompt = buildPrompt(question, weakContext ? List.of() : passages, null, weakContext);
        Verdict verdict;
        try {
            verdict = parse(llmClient.complete(SYSTEM_PROMPT, prompt));
        } catch (RuntimeException e) {
            return new Preview(false, "", 0, List.of(), "the AI could not be reached; try again");
        }
        List<String> sources = weakContext ? List.of()
                : passages.stream().map(RetrievalService.Passage::sourceTitle).filter(java.util.Objects::nonNull).distinct().limit(3).toList();
        boolean ok = verdict.answered() && !verdict.reply().isBlank() && verdict.confidence() >= minConfidence;
        String why = ok ? "" : weakContext ? "nothing in your knowledge matches this question"
                : !verdict.answered() || verdict.reply().isBlank() ? "your knowledge does not answer this question"
                : "the AI was not sure enough of its answer";
        return new Preview(ok, ok ? verdict.reply() : "", round(verdict.confidence()), sources, why);
    }

    /**
     * The reply as a person at the business would type it: no em or en dashes, which models
     * reach for constantly and which read as machine-written. The prompt asks for this too; this
     * makes sure. A range ("9–6", "Mon–Fri") becomes a hyphen; any other dash becomes a comma.
     */
    static String plainPunctuation(String text) {
        if (text == null || text.isEmpty()) return text;
        String s = text.replaceAll("(\\d)\\s*[\u2013\u2014]\\s*(\\d)", "$1-$2")
                       .replaceAll("(?<=\\p{L})\u2013(?=\\p{L})", "-")
                       .replaceAll("\\s*[\u2013\u2014]+\\s*", ", ")
                       .replaceAll("^,\\s*", "")
                       .replaceAll(",\\s*([,.!?:;])", "$1")
                       .replaceAll(" {2,}", " ");
        return s.strip();
    }

    /** A reply we could not read: treated as a refusal, and as a real customer. */
    private static Verdict unreadable() {
        return new Verdict(true, false, 0, "");
    }

    /**
     * Models wrap JSON in prose or a code fence often enough that this has to be tolerant —
     * but a reply that cannot be parsed is treated as a refusal, never sent raw.
     */
    private Verdict parse(String raw) {
        try {
            String json = raw.strip();
            int start = json.indexOf('{');
            int end = json.lastIndexOf('}');
            if (start < 0 || end <= start) return unreadable();

            JsonNode node = objectMapper.readTree(json.substring(start, end + 1));
            return new Verdict(
                    // Defaults to related. A model that omits the field, or an older one that
                    // does not know about it, must not have its silence read as "this customer
                    // is a nuisance" — the cost of being wrong that way is a closed
                    // conversation, against a needless handover the other way.
                    node.path("related").asBoolean(true),
                    node.path("answered").asBoolean(false),
                    node.path("confidence").asDouble(0),
                    node.path("reply").asString(""));
        } catch (Exception e) {
            log.warn("Could not parse the model's reply as JSON: {}", abbreviate(raw));
            return unreadable();
        }
    }

    /**
     * Hand over to a human: assign someone, and tell the customer so they are not left
     * watching silence.
     *
     * The acknowledgement is sent only on the transition into OPEN_FOR_AGENT. Without that
     * check, a customer asking three things we cannot answer would be told three times that a
     * colleague is coming.
     */
    private void escalate(ConversationThread thread, SocialPage page, String customerId, String reason) {
        boolean alreadyWaiting = thread.getStatus() == ThreadStatus.OPEN_FOR_AGENT;

        ConversationThread escalated = threadService.escalate(thread.getId(), reason);
        escalated.setEscalationReason(reason);
        trace.here(TraceRecorder.Kind.HANDOVER, "Escalated to a person", reason,
                TraceRecorder.of("reason", reason, "already waiting for a person", alreadyWaiting),
                TraceRecorder.of("status", String.valueOf(escalated.getStatus())));

        // Assign the least-loaded member, so the conversation belongs to someone rather than
        // sitting in a queue nobody owns.
        User assignee = null;
        if (page != null && escalated.getAssignedAgentId() == null) {
            assignee = agentRouting.pickAgent(page.getOrganization()).orElse(null);
            if (assignee != null) {
                escalated.setAssignedAgentId(assignee.getId().toString());
            }
            trace.here(TraceRecorder.Kind.HANDOVER, "Assign the least-loaded staff member",
                    assignee == null ? "nobody available" : assignee.getFirstName() + " " + assignee.getLastName(),
                    TraceRecorder.of("rule", "fewest open conversations among members who are available and online; ties broken at random"),
                    assignee == null ? TraceRecorder.of("assigned", "nobody available (the tenant and admins are alerted; it goes to the first person who becomes available)")
                                     : TraceRecorder.of("assigned", assignee.getFirstName() + " " + assignee.getLastName(),
                                              "email", assignee.getEmail(), "role", assignee.getRole().name()));
        } else if (escalated.getAssignedAgentId() != null) {
            trace.here(TraceRecorder.Kind.HANDOVER, "Assign the least-loaded staff member", "already assigned",
                    null, TraceRecorder.of("assigned staff member id", escalated.getAssignedAgentId()));
        }
        threadRepository.save(escalated);

        // Tell them, by browser notification and by email. Only on the transition, so a
        // customer asking several unanswerable things does not buzz someone several times.
        // Write the brief so a handover never lands someone in forty unread messages — but
        // only once the conversation has gone quiet, since summarising mid-exchange captures
        // a half-finished picture.
        if (!alreadyWaiting) {
            summaryService.scheduleWhenQuiet(escalated.getId());
        }

        if (assignee != null && !alreadyWaiting) {
            notifyAssignee(assignee, escalated, reason);
            trace.here(TraceRecorder.Kind.NOTIFY, "Alert the staff member",
                    assignee.getFirstName() + ": push, bell, email",
                    TraceRecorder.of("to", assignee.getEmail(), "reason", reason),
                    TraceRecorder.of("channels", List.of("browser push", "notification bell", "email")));
        } else if (alreadyWaiting) {
            trace.here(TraceRecorder.Kind.NOTIFY, "Alert the staff member", "not repeated",
                    null, TraceRecorder.of("why", "the conversation was already waiting for a person; one alert per handover"));
        } else if (!alreadyWaiting && page != null && escalated.getAssignedAgentId() == null) {
            trace.here(TraceRecorder.Kind.NOTIFY, "Alert the tenant and admins", "nobody to assign",
                    TraceRecorder.of("reason", reason), TraceRecorder.of("channels", List.of("browser push", "notification bell")));
            // Nobody owns it: routing found no active member. Someone still has to hear about
            // it, so the workspace's owners and admins do. Checked on the thread rather than on
            // `assignee`, which is also null for a conversation that already had an owner —
            // telling admins "nobody is assigned" about an assigned conversation would be a lie.
            coverage.nobodyOn(page.getOrganization(), escalated, reason);
        }

        if (!alreadyWaiting && page != null && customerId != null && !handoverText(page).isBlank()) {
            // Nobody to take it: "shortly" would be a promise nobody keeps, so the customer is
            // told when the team is back instead (CoverageService), unless someone is due now.
            String away = escalated.getAssignedAgentId() == null
                    ? coverage.awayNotice(page.getOrganization(), java.time.Instant.now()) : null;
            trace.here(TraceRecorder.Kind.DECISION, "Is anyone on to reply?",
                    away == null ? "yes, or due now" : "no, the customer is told when",
                    null, TraceRecorder.of("notice", away == null ? "handover" : away));
            if (away != null) sendNotice(page, customerId, away);
            else sendHandoverNotice(page, customerId);
        }
    }

    private void notifyAssignee(User agent, ConversationThread thread, String reason) {
        // The buzz first: it is the one that arrives while they are away from the dashboard,
        // and it must not wait on an email round trip to Resend.
        agentNotifications.escalated(agent, thread, reason);

        // Email only if they want it (Settings); the push and the bell above always happen.
        if (!agent.isEmailAlerts()) return;
        try {
            String customer = thread.getCustomerName() == null ? "A customer" : thread.getCustomerName();
            String link = publicUrl.get() + "/dashboard/inbox";
            String body = """
                    <p style="font-size:15px;line-height:1.6;">
                      <strong>%s</strong> is waiting for a reply on %s, because %s.
                    </p>
                    <p style="font-size:14px;color:#344054;background:#f7f8fa;padding:12px 14px;
                              border-radius:8px;margin:16px 0;">%s</p>
                    %s
                    """.formatted(escape(customer),
                            thread.getPlatform() == null ? "your inbox" : escape(thread.getPlatform().toLowerCase()),
                            escape(reason),
                            escape(thread.getLastMessagePreview() == null ? "" : thread.getLastMessagePreview()),
                            emailService.button(link, "Open the inbox"));

            String text = "%s is waiting for a reply, because %s.%n%n%s%n%nOpen the inbox: %s"
                    .formatted(customer, reason,
                            thread.getLastMessagePreview() == null ? "" : thread.getLastMessagePreview(), link);

            emailService.send(agent.getEmail(), customer + " needs a reply", 
                    emailService.layout("A conversation needs you", body), text);
        } catch (Exception e) {
            log.warn("Could not notify the assigned agent: {}", e.getMessage());
        }
    }

    /** Customer names and message previews are untrusted input and land in HTML. */
    private static String escape(String value) {
        return value == null ? "" : value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private void sendHandoverNotice(SocialPage page, String customerId) {
        sendNotice(page, customerId, handoverText(page));
    }

    /** The workspace's own wording if it set one in Settings, otherwise the default. */
    private String handoverText(SocialPage page) {
        String own = page == null || page.getOrganization() == null ? null : page.getOrganization().getHandoverMessage();
        return own != null && !own.isBlank() ? own : handoverMessage == null ? "" : handoverMessage;
    }

    private String closingText(SocialPage page) {
        String own = page == null || page.getOrganization() == null ? null : page.getOrganization().getClosingMessage();
        return own != null && !own.isBlank() ? own : unrelatedMessage == null ? "" : unrelatedMessage;
    }

    /** The built-in wording, shown on the Settings page as what an empty field means. */
    public String defaultHandoverMessage() { return handoverMessage == null ? "" : handoverMessage; }

    public String defaultClosingMessage() { return unrelatedMessage == null ? "" : unrelatedMessage; }

    private void sendNotice(SocialPage page, String customerId, String text) {
        try {
            Map<String, Object> response = channelSender
                    .sendText(page, customerId, text, null).block();
            String metaMessageId = response == null ? null : (String) response.get("message_id");
            trace.here(TraceRecorder.Kind.ACTION, "Message sent to the customer", "sent",
                    TraceRecorder.of("text", text), TraceRecorder.of("meta message id", String.valueOf(metaMessageId)));
            syncService.saveOutboundMessage(metaMessageId, customerId, text,
                    page.getId(), null, page.getOrganization().getApiKey());
            if (metaMessageId != null) {
                messageRepository.findByMetaMessageId(metaMessageId).ifPresent(saved -> {
                    saved.setAiGenerated(true);
                    messageRepository.save(saved);
                });
            }
        } catch (Exception e) {
            // The handover itself already succeeded; failing to announce it is not a reason
            // to lose that.
            log.warn("Could not send the notice: {}", e.getMessage());
            trace.here(TraceRecorder.Kind.ERROR, "Message sent to the customer", "failed",
                    TraceRecorder.of("text", text), TraceRecorder.of("error", String.valueOf(e.getMessage())));
        }
    }

    /**
     * Turns an attachment into something answerable.
     *
     * @return a sentence standing in for the customer's question, or null when the
     *         attachment cannot be read — a voice note, a video, a file
     */
    private String readAttachment(SocialMessage message) {
        long started = System.nanoTime();
        String read = readAttachmentUntraced(message);
        trace.here(TraceRecorder.Kind.MODEL,
                "audio".equals(message.getAttachmentType()) ? "Transcribe the voice note" : "Describe the photo",
                read == null ? "could not be read" : "read",
                TraceRecorder.of("attachment", String.valueOf(message.getAttachmentType()),
                       "model", "image".equals(message.getAttachmentType()) ? "vision model" : "speech-to-text"),
                read == null ? TraceRecorder.of("result", "nothing readable") : TraceRecorder.of("text", read),
                TraceRecorder.since(started));
        return read;
    }

    private String readAttachmentUntraced(SocialMessage message) {
        String type = message.getAttachmentType();
        byte[] bytes = attachments.fetch(message.getAttachmentUrl());
        if (bytes == null) return null;

        if ("image".equals(type)) {
            String described = llmClient.describeImage(bytes, "image/jpeg");
            return blank(described) ? null : described;
        }

        if ("audio".equals(type)) {
            // Meta sends AAC in an MP4 container; the chat APIs take MP3. A model that cannot
            // hear returns nothing, and the caller hands the conversation to a person.
            byte[] mp3 = mediaService.toMp3(bytes);
            if (mp3 == null) return null;
            String spoken = llmClient.transcribe(mp3);
            if (blank(spoken)) return null;

            // Keep it: an agent picking this conversation up needs to know what was said, and
            // re-transcribing on every view would be both slow and wasteful.
            int written = messageRepository.saveTranscript(message.getId(), spoken);
            log.debug("Stored transcript for {} ({} row)", message.getId(), written);
            return spoken;
        }

        return null;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private String describeUnreadable(SocialMessage message) {
        String type = message.getAttachmentType();
        if ("audio".equals(type)) return "the customer sent a voice message, which the AI cannot listen to";
        if ("video".equals(type)) return "the customer sent a video, which the AI cannot watch";
        if ("image".equals(type)) return "the customer sent an image the AI could not read";
        return "the customer sent an attachment the AI cannot open";
    }

    /**
     * One more message that had nothing to do with the business.
     *
     * The first few are answered as conversation — people do say hello, and a customer's odd
     * aside should not get them shut out. A run of them is someone using the page as a free
     * chatbot, and the AI closes the conversation itself rather than paying for every turn and
     * eventually putting it in front of an agent.
     */
    /**
     * Acts on the triage when it is sure, and reports whether it did. Anything it is not sure
     * of — and any failure to reach Jev — returns false and the normal pipeline answers.
     */
    private boolean firewall(SocialMessage message, ConversationThread thread, SocialPage page) {
        MessageTriageService.Action action = triageService.triage(message.getId())
                .map(MessageTriageService::actionOf)
                .orElse(MessageTriageService.Action.NONE);
        trace.here(TraceRecorder.Kind.DECISION, "Firewall: sure of an action?",
                action == MessageTriageService.Action.NONE ? "not sure, answer normally" : action.name(),
                TraceRecorder.of("mode", "on"), TraceRecorder.of("action", action.name()));
        String customerId = message.getSenderId();
        switch (action) {
            case ESCALATE_INJECTION -> escalate(thread, page, customerId,
                    EscalationReasons.INJECTION);
            case ESCALATE_HUMAN -> escalate(thread, page, customerId,
                    EscalationReasons.ASKED_FOR_PERSON);
            case GREET -> {
                sendNotice(page, customerId, greetingReply);
                resetOffTopic(thread);
            }
            case THANK -> {
                sendNotice(page, customerId, thanksReply);
                resetOffTopic(thread);
            }
            case OFF_TOPIC -> handleUnrelated(thread, page, customerId);
            case NONE -> {
                return false;
            }
        }
        log.info("Firewall handled message {} as {} — the reply model was not called",
                message.getId(), action);
        return true;
    }

    private void handleUnrelated(ConversationThread thread, SocialPage page, String customerId) {
        int streak = thread.getOffTopicStreak() + 1;
        thread.setOffTopicStreak(streak);
        trace.here(TraceRecorder.Kind.DECISION, "Off-topic streak",
                streak < offTopicLimit ? streak + " of " + offTopicLimit + ", escalate and keep counting"
                                       : streak + " of " + offTopicLimit + ", close the conversation",
                TraceRecorder.of("streak", streak, "limit", offTopicLimit), null);

        if (streak < offTopicLimit) {
            threadRepository.updateOffTopic(thread.getId(), streak, thread.isUnrelated());
            log.info("Unrelated message {} of {} on thread {}", streak, offTopicLimit, thread.getId());
            escalateQuietlyOrWait(thread, page, customerId);
            return;
        }

        log.info("Closing thread {} as unrelated after {} off-topic messages", thread.getId(), streak);
        thread.setUnrelated(true);
        thread.setOffTopicStreak(streak);
        threadRepository.updateOffTopic(thread.getId(), streak, true);

        if (page != null && customerId != null && !closingText(page).isBlank()) {
            sendNotice(page, customerId, closingText(page));
        }
        threadService.resolve(thread.getId());
        trace.here(TraceRecorder.Kind.END, "Conversation closed", "off-topic three times in a row",
                null, TraceRecorder.of("status", "RESOLVED", "marked unrelated", true));
    }

    /**
     * Below the limit an unrelated message still gets a human eventually — the count is a
     * safeguard against abuse, not a reason to ignore someone who might be a real customer
     * phrasing things oddly.
     */
    private void escalateQuietlyOrWait(ConversationThread thread, SocialPage page, String customerId) {
        escalate(thread, page, customerId, EscalationReasons.OFF_TOPIC);
    }

    private void resetOffTopic(ConversationThread thread) {
        if (thread.getOffTopicStreak() != 0) {
            thread.setOffTopicStreak(0);
            // Only the streak: `thread` was loaded when this reply began, and another
            // message's reply may have escalated the conversation since.
            threadRepository.updateOffTopic(thread.getId(), 0, thread.isUnrelated());
        }
    }

    /**
     * An angry customer goes to a person (report Table 10, test 4), even when the AI could
     * answer the words: being upset is what a person is for. Only while the AI still has the
     * conversation, so one already waiting for or with a person is not alerted again. The mood
     * is read after the reply, so the AI may have answered this message first; the handover
     * follows straight after it.
     */
    public void escalateForMood(UUID messageId, UUID pageId) {
        escalateForMood(messageId, pageId, EscalationReasons.ANGRY);
    }

    /** As above, with the reason the person is given: angry, or an unhappy complaint. */
    public void escalateForMood(UUID messageId, UUID pageId, String reason) {
        trace.begin(messageId);
        try {
            SocialMessage message = messageRepository.findWithThreadById(messageId).orElse(null);
            if (message == null || message.getThread() == null
                    || message.getThread().getStatus() != ThreadStatus.AI_HANDLING) return;
            SocialPage page = pageRepository.findWithOrganizationById(pageId).orElse(null);
            escalate(message.getThread(), page, message.getSenderId(), reason);
        } catch (Exception e) {
            log.error("Could not hand an angry customer to a person", e);
        } finally {
            trace.end();
        }
    }

    /** Used when the reply itself blew up: a customer must not be left with silence. */
    public void escalateAfterFailure(UUID messageId, String reason) {
        trace.begin(messageId);
        trace.here(TraceRecorder.Kind.ERROR, "The reply failed", reason, null, null);
        try {
            // With its page and customer, so routing picks someone, they are alerted and the
            // customer is told; without them nobody heard about these handovers (9 of 57 by 1 Dec).
            messageRepository.findWithThreadById(messageId).ifPresent(message -> {
                ConversationThread thread = message.getThread();
                if (thread == null) return;
                SocialPage page = thread.getSocialPage() == null ? null
                        : pageRepository.findWithOrganizationById(thread.getSocialPage().getId()).orElse(null);
                escalate(thread, page, message.getSenderId(), reason);
            });
        } catch (Exception e) {
            log.error("Could not escalate after a failed AI reply", e);
        } finally {
            trace.end();
        }
    }

    private static double round(double value) {
        return Math.round(value * 1000) / 1000.0;
    }

    private static String abbreviate(String text) {
        if (text == null) return "";
        String flat = text.replace('\n', ' ').strip();
        return flat.length() <= 70 ? flat : flat.substring(0, 70) + "…";
    }
}
