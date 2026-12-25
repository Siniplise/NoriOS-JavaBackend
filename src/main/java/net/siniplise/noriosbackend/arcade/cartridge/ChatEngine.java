package net.siniplise.noriosbackend.arcade.cartridge;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code chat} 卡带的服务端状态机 —— 与 Nori.Web 的 Rust 版
 * ({@code nori-core/src/cartridges/chat.rs}) 同形。
 *
 * <h2>为什么改成现在这样</h2>
 * 她的一条回复分多块（块 = 段/句），每块带着 {@code isSpeech} 和一个自己的 blockId。
 * 文字<b>什么时候显示</b>由两个「已经播到哪儿」的游标决定：
 * <ul>
 *   <li>{@code startedThrough}：前端已经开始播的块（由前端 dispatch {@code audioStarted} 推进）；</li>
 *   <li>{@code presentedThrough}：前端已经播完的块（{@code audioDone} 推进）。</li>
 * </ul>
 * audio 演示模式下，语音块要等 {@code startedThrough >= blockId} 才会被揭出来，
 * 所以玩家看到的字是一句一句跟着声音出现的；没语音时由 {@code SessionRuntime}
 * 的兜底流程替前端补 audioStarted / audioDone。
 *
 * <h2>state 形状</h2>
 * {@code {operations, nextMessageId, turn:{operationId,phase,outcome}, presentationMode, lines}}。
 * {@code lines} 的元素是 {@code {type,messageId,content,createdAt,sender,blockId,isSpeech,blockType,emotion?}}。
 * 只在这里追加的 lines 才进前端；{@code append_lines} 只收 player_message / agent_message 事件。
 */
public final class ChatEngine implements CartridgeEngine {

    public static final String ID = "chat";

    /** 与 Rust {@code chat.rs} 的 EMOTIONS 一致；不在这里的情绪落成 neutral。 */
    public static final Set<String> EMOTIONS = Set.of(
            "happy", "excited", "sad", "angry", "fearful", "disgusted", "surprised",
            "doubtful", "dizzy", "serious", "neutral");

    private static final int MAX_LINES = 200;
    private static final int TRIM_LINES = 50;
    private static final int MAX_PLAYER_TEXT = 100;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Override
    public String cartridgeId() {
        return ID;
    }

    @Override
    public ObjectNode initialState() {
        ObjectNode state = MAPPER.createObjectNode();
        state.putObject("operations");
        state.put("nextMessageId", 1);
        ObjectNode turn = state.putObject("turn");
        turn.put("operationId", (String) null);
        turn.put("phase", "idle");
        turn.put("outcome", (String) null);
        state.put("presentationMode", "audio");
        state.putArray("lines");
        return state;
    }

    @Override
    public ApplyResult reduce(JsonNode state, String actor, JsonNode cmd) {
        if (cmd == null || !cmd.isObject()) {
            throw new CommandRejected("cmd must be an object");
        }
        String type = cmd.path("type").asString(null);
        if (type == null || type.isBlank()) {
            throw new CommandRejected("cmd.type is required");
        }
        ObjectNode next = ((ObjectNode) state).deepCopy();
        ObjectNode operations = ensureObject(next, "operations");
        ObjectNode turn = ensureObject(next, "turn");
        ArrayNode lines = ensureArray(next, "lines");
        ArrayNode events = MAPPER.createArrayNode();
        ObjectNode result = MAPPER.createObjectNode();
        int nextMessageId = next.path("nextMessageId").asInt(0);

        switch (type) {
            case "playerMessage" -> {
                requireActor(actor, "player", type);
                String text = sanitizePlayerText(cmd.path("text").asString(null));
                String messageId = "msg_" + nextMessageId;
                ObjectNode event = MAPPER.createObjectNode();
                event.put("type", "player_message");
                event.put("messageId", messageId);
                event.put("content", text);
                event.put("createdAt", System.currentTimeMillis());
                appendLines(lines, events, event);
                next.put("nextMessageId", nextMessageId + 1);
                result.put("messageId", messageId);
            }
            case "agentMessage" -> {
                requireActor(actor, "agent", type);
                String text = cmd.path("text").asString(null);
                if (text == null) {
                    throw new CommandRejected("chat agentMessage.text is required");
                }
                String messageId = "msg_" + nextMessageId;
                ObjectNode event = MAPPER.createObjectNode();
                event.put("type", "agent_message");
                event.put("messageId", messageId);
                event.put("content", text);
                event.put("createdAt", System.currentTimeMillis());
                appendLines(lines, events, event);
                next.put("nextMessageId", nextMessageId + 1);
                result.put("messageId", messageId);
            }
            case "setPresentationMode" -> {
                String mode = cmd.path("presentationMode").asString(null);
                if (!"audio".equals(mode) && !"text".equals(mode)) {
                    throw new CommandRejected("presentationMode must be audio|text");
                }
                String current = next.path("presentationMode").asString("audio");
                if (!mode.equals(current)) {
                    next.put("presentationMode", mode);
                    if ("text".equals(mode)) {
                        for (JsonNode value : operations) {
                            ObjectNode op = (ObjectNode) value;
                            op.putObject("pendingStarted").removeAll();
                            op.putObject("pendingPresented").removeAll();
                            int started = op.path("startedThrough").asInt(-1);
                            int presented = op.path("presentedThrough").asInt(-1);
                            int highestPending = -1;
                            JsonNode pendingBlocks = op.path("pendingBlocks");
                            if (pendingBlocks.isObject()) {
                                for (Iterator<String> keys = pendingBlocks.propertyNames().iterator();
                                        keys.hasNext(); ) {
                                    try {
                                        highestPending = Math.max(highestPending, Integer.parseInt(keys.next()));
                                    } catch (NumberFormatException ignored) {
                                        // 非法键忽略
                                    }
                                }
                            }
                            int snap = Math.max(Math.max(started, presented), highestPending);
                            op.put("startedThrough", snap);
                            op.put("presentedThrough", snap);
                        }
                        for (JsonNode value : operations) {
                            ObjectNode op = (ObjectNode) value;
                            revealAvailable(next, op, events, lines);
                        }
                    }
                }
                result.put("presentationMode", mode);
            }
            case "ingestBlock" -> {
                Result out = ingestBlock(next, operations, lines, actor, cmd, events);
                result = out.result;
            }
            case "audioStarted", "audioDone" -> audioProgress(next, operations, lines, type, cmd, events, result);
            case "operationStarted" -> {
                String operationId = requiredText(cmd, "operationId", type);
                ObjectNode newTurn = MAPPER.createObjectNode();
                newTurn.put("operationId", operationId);
                newTurn.put("phase", "executing");
                newTurn.put("outcome", (String) null);
                next.set("turn", newTurn);
                result.set("turn", newTurn.deepCopy());
            }
            case "operationCompleted", "operationSettled" -> {
                String operationId = requiredText(cmd, "operationId", type);
                String outcome = cmd.path("outcome").asString(null);
                if (outcome == null || !Set.of("completed", "partial", "aborted", "error").contains(outcome)) {
                    throw new CommandRejected("Invalid " + type + " payload");
                }
                String currentOp = turn.path("operationId").isNull()
                        ? null
                        : turn.path("operationId").asString(null);
                if (currentOp == null || currentOp.equals(operationId)) {
                    ObjectNode newTurn = MAPPER.createObjectNode();
                    if ("operationCompleted".equals(type)) {
                        newTurn.put("operationId", operationId);
                        newTurn.put("phase", "presenting");
                        newTurn.put("outcome", outcome);
                    } else {
                        newTurn.put("operationId", (String) null);
                        newTurn.put("phase", "idle");
                        newTurn.put("outcome", (String) null);
                    }
                    next.set("turn", newTurn);
                    result.set("turn", newTurn.deepCopy());
                }
            }
            case "applyCut" -> {
                String operationId = requiredText(cmd, "operationId", type);
                JsonNode proposedNode = cmd.path("proposedCut");
                if (proposedNode.isMissingNode() || proposedNode.isNull() || proposedNode.isBoolean()
                        || !proposedNode.isIntegralNumber()) {
                    throw new CommandRejected("Invalid applyCut payload");
                }
                int proposed = proposedNode.asInt();
                JsonNode existing = operations.path(operationId);
                String currentOp = turn.path("operationId").isNull()
                        ? null
                        : turn.path("operationId").asString(null);
                if (!existing.isObject() && !operationId.equals(currentOp)) {
                    result.put("cutBlockId", proposed);
                } else {
                    ObjectNode op;
                    if (existing.isObject()) {
                        op = (ObjectNode) existing;
                    } else {
                        op = newOperation(actor);
                        operations.set(operationId, op);
                    }
                    int cut = proposed;
                    if (op.has("cutBlockId") && op.path("cutBlockId").isIntegralNumber()) {
                        cut = Math.min(op.path("cutBlockId").asInt(), proposed);
                    }
                    op.put("cutBlockId", cut);
                    ObjectNode pending = ensureObject(op, "pendingBlocks");
                    Iterator<Map.Entry<String, JsonNode>> it = pending.properties().iterator();
                    List<String> drop = new ArrayList<>();
                    while (it.hasNext()) {
                        Map.Entry<String, JsonNode> e = it.next();
                        try {
                            if (Integer.parseInt(e.getKey()) > cut) {
                                drop.add(e.getKey());
                            }
                        } catch (NumberFormatException ignored) {
                            // 非法键不该出现；忽略即可
                        }
                    }
                    for (String key : drop) {
                        pending.remove(key);
                    }
                    result.put("cutBlockId", cut);
                }
            }
            default -> throw new CommandRejected("Unknown chat command: " + type);
        }
        return new ApplyResult(next, result, events);
    }

    private record Result(ObjectNode result) {
    }

    private Result ingestBlock(ObjectNode state, ObjectNode operations, ArrayNode lines, String actor,
                               JsonNode cmd, ArrayNode events) {
        String operationId = requiredText(cmd, "operationId", "ingestBlock");
        String messageId = requiredText(cmd, "messageId", "ingestBlock");
        JsonNode blockIdNode = cmd.path("blockId");
        if (blockIdNode.isMissingNode() || blockIdNode.isNull() || blockIdNode.isBoolean()
                || !blockIdNode.isIntegralNumber() || blockIdNode.asInt() < 0) {
            throw new CommandRejected("Invalid ingestBlock payload");
        }
        int blockId = blockIdNode.asInt();
        String content = requiredText(cmd, "content", "ingestBlock");
        String blockType = requiredText(cmd, "blockType", "ingestBlock");
        JsonNode speechNode = cmd.path("isSpeech");
        if (!speechNode.isBoolean()) {
            throw new CommandRejected("Invalid ingestBlock payload");
        }
        boolean isSpeech = speechNode.asBoolean();
        String emotion = null;
        if (cmd.has("emotion") && !cmd.path("emotion").isNull()) {
            emotion = cmd.path("emotion").asString(null);
            if (emotion == null || !EMOTIONS.contains(emotion)) {
                throw new CommandRejected("Invalid emotion");
            }
        }
        ObjectNode op = operations.path(operationId).isObject()
                ? (ObjectNode) operations.get(operationId)
                : null;
        if (op == null) {
            op = newOperation(actor);
            operations.set(operationId, op);
        }
        ObjectNode result = MAPPER.createObjectNode();
        ArrayNode revealedIds = result.putArray("revealedBlockIds");
        if (op.has("cutBlockId") && op.path("cutBlockId").isIntegralNumber()
                && blockId > op.path("cutBlockId").asInt()) {
            return new Result(result);
        }
        int alreadyRevealed = op.path("revealedThrough").asInt(-1);
        ObjectNode pending = ensureObject(op, "pendingBlocks");
        if (blockId > alreadyRevealed && !pending.has(String.valueOf(blockId))) {
            ObjectNode block = MAPPER.createObjectNode();
            block.put("messageId", messageId);
            block.put("blockId", blockId);
            block.put("blockType", blockType);
            block.put("content", content);
            block.put("isSpeech", isSpeech);
            if (emotion != null) {
                block.put("emotion", emotion);
            }
            pending.set(String.valueOf(blockId), block);
        }
        List<ObjectNode> newEvents = revealAvailable(state, op, events, lines);
        for (ObjectNode event : newEvents) {
            revealedIds.add(event.path("blockId").asInt());
        }
        return new Result(result);
    }

    private void audioProgress(ObjectNode state, ObjectNode operations, ArrayNode lines, String type,
                              JsonNode cmd, ArrayNode events, ObjectNode result) {
        String operationId = requiredText(cmd, "operationId", type);
        JsonNode blockIdNode = cmd.path("blockId");
        if (blockIdNode.isMissingNode() || blockIdNode.isNull() || blockIdNode.isBoolean()
                || !blockIdNode.isIntegralNumber()) {
            throw new CommandRejected("Invalid " + type + " payload");
        }
        int blockId = blockIdNode.asInt();
        String field = "audioStarted".equals(type) ? "startedThrough" : "presentedThrough";
        ObjectNode op = operations.path(operationId).isObject()
                ? (ObjectNode) operations.get(operationId)
                : null;
        if (op == null) {
            result.put(field, -1);
            return;
        }
        int started = op.path("startedThrough").asInt(-1);
        int presented = op.path("presentedThrough").asInt(-1);
        boolean cut = op.has("cutBlockId") && op.path("cutBlockId").isIntegralNumber()
                && blockId > op.path("cutBlockId").asInt();
        if (!cut) {
            if ("audioStarted".equals(type)) {
                ObjectNode pendingStarted = ensureObject(op, "pendingStarted");
                op.put("startedThrough", advanceContiguous(started, blockId, pendingStarted));
            } else if (blockId > presented) {
                ObjectNode pendingPresented = ensureObject(op, "pendingPresented");
                pendingPresented.put(String.valueOf(blockId), true);
            }
            flushPresented(op);
            revealAvailable(state, op, events, lines);
        }
        result.put(field, op.path(field).asInt(-1));
    }

    private ObjectNode newOperation(String actor) {
        ObjectNode op = MAPPER.createObjectNode();
        op.put("revealedThrough", -1);
        op.put("startedThrough", -1);
        op.put("presentedThrough", -1);
        op.put("lastRevealedBlockIsSpeech", false);
        op.putObject("pendingBlocks");
        op.putObject("pendingStarted");
        op.putObject("pendingPresented");
        op.put("ingestingActor", actor == null ? "agent" : actor);
        return op;
    }

    private static int advanceContiguous(int current, int target, ObjectNode pending) {
        if (target <= current) {
            return current;
        }
        // 游标只按「连续已开始」推进：乱序先到 1 时 startedThrough 仍停在 -1（等 0 补齐），
        // 这样揭示条件 startedThrough >= blockId 不会被误判。
        pending.put(String.valueOf(target), true);
        while (pending.has(String.valueOf(current + 1))) {
            pending.remove(String.valueOf(current + 1));
            current++;
        }
        return current;
    }

    private static void flushPresented(ObjectNode op) {
        ObjectNode pendingPresented = ensureObject(op, "pendingPresented");
        int presented = op.path("presentedThrough").asInt(-1);
        int started = op.path("startedThrough").asInt(-1);
        while (true) {
            int next = presented + 1;
            if (pendingPresented.has(String.valueOf(next)) && next <= started) {
                pendingPresented.remove(String.valueOf(next));
                presented = next;
                op.put("presentedThrough", next);
            } else {
                break;
            }
        }
    }

    private List<ObjectNode> revealAvailable(ObjectNode state, ObjectNode op, ArrayNode events, ArrayNode lines) {
        List<ObjectNode> revealedEvents = new ArrayList<>();
        ObjectNode pending = ensureObject(op, "pendingBlocks");
        boolean hasCut = op.has("cutBlockId") && op.path("cutBlockId").isIntegralNumber();
        int cut = hasCut ? op.path("cutBlockId").asInt() : Integer.MAX_VALUE;
        while (true) {
            int revealed = op.path("revealedThrough").asInt(-1);
            if (hasCut && revealed >= cut) {
                break;
            }
            int blockId = revealed + 1;
            JsonNode blockNode = pending.get(String.valueOf(blockId));
            if (blockNode == null || !blockNode.isObject()) {
                break;
            }
            ObjectNode block = (ObjectNode) blockNode;
            boolean isSpeech = block.path("isSpeech").asBoolean(false);
            int started = op.path("startedThrough").asInt(-1);
            // 逐句揭示：不论 audio 还是 text 模式，语音块都要等前端回执（audioStarted）才显示。
            // （text 模式下不再一见块就整段冒出；setPresentationMode 切到 text 仍会把挂起的补揭示。）
            if (isSpeech && started < blockId) {
                break;
            }
            pending.remove(String.valueOf(blockId));
            op.put("revealedThrough", blockId);
            op.put("lastRevealedBlockIsSpeech", isSpeech);

            String actor = op.path("ingestingActor").asString("agent");
            ObjectNode event = MAPPER.createObjectNode();
            event.put("type", "player".equals(actor) ? "player_message" : "agent_message");
            event.put("messageId", block.path("messageId").asString(""));
            event.put("blockId", blockId);
            event.put("content", block.path("content").asString(""));
            event.put("createdAt", System.currentTimeMillis());
            event.put("isSpeech", isSpeech);
            event.put("blockType", block.path("blockType").asString("text"));
            if (block.has("emotion")) {
                event.put("emotion", block.path("emotion").asString(null));
            }
            appendLines(lines, events, event);
            revealedEvents.add(event);

            int presented = op.path("presentedThrough").asInt(-1);
            if (!isSpeech) {
                op.put("presentedThrough", Math.max(presented, blockId));
            }
            if (!isSpeech) {
                ObjectNode pendingStarted = ensureObject(op, "pendingStarted");
                op.put("startedThrough", advanceContiguous(op.path("startedThrough").asInt(-1), blockId, pendingStarted));
            }
        }
        return revealedEvents;
    }

    private static void appendLines(ArrayNode lines, ArrayNode events, ObjectNode event) {
        String type = event.path("type").asString("");
        if (!"player_message".equals(type) && !"agent_message".equals(type)) {
            return;
        }
        events.add(event.deepCopy());
        ObjectNode line = event.deepCopy();
        line.remove("type");
        line.put("sender", "player_message".equals(type) ? "player" : "agent");
        lines.add(line);
        if (lines.size() >= MAX_LINES) {
            List<JsonNode> keep = new ArrayList<>();
            for (int i = TRIM_LINES; i < lines.size(); i++) {
                keep.add(lines.get(i));
            }
            lines.removeAll();
            lines.addAll(keep);
        }
    }

    private static void requireActor(String actor, String expected, String type) {
        if (!expected.equals(actor)) {
            throw new CommandRejected(type + " must be sent by " + expected + ", not " + actor);
        }
    }

    private static String requiredText(JsonNode cmd, String field, String type) {
        JsonNode node = cmd.path(field);
        String value = node.isString() ? node.asString() : null;
        if (value == null) {
            throw new CommandRejected("Invalid " + type + " payload");
        }
        return value;
    }

    /** 与 Rust/前端 {@code sanitizeChatText} 对齐：控制符与换行变空格、压空白、trim、最多 100 个码点。 */
    static String sanitizePlayerText(String raw) {
        if (raw == null) {
            throw new CommandRejected("player text must be sanitized and at most 100 characters");
        }
        String cleaned = raw.replaceAll("[\\r\\n\\x00-\\x1f\\x7f\\u2028\\u2029]", " ")
                .replaceAll("\\s+", " ")
                .strip();
        int codePoints = cleaned.codePointCount(0, cleaned.length());
        if (codePoints == 0 || codePoints > MAX_PLAYER_TEXT) {
            throw new CommandRejected("player text must be sanitized and at most 100 characters");
        }
        return cleaned;
    }

    private static ObjectNode ensureObject(ObjectNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node instanceof ObjectNode object) {
            return object;
        }
        return parent.putObject(field);
    }

    private static ArrayNode ensureArray(ObjectNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node instanceof ArrayNode array) {
            return array;
        }
        return parent.putArray(field);
    }
}
