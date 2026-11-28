package com.soothingtech.glean.ingest.ocr;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.ingest.config.IngestProperties;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 截图批量识别与合并服务：
 * - 单次最多 5 张图片；
 * - 单张不超过 ingest.max_attachment_mb（默认 10 MB），超限返回 413 E1002；
 * - 调用 OcrEngineProvider 并通过 ChatScreenshotParser 解析每张图，再把同一次提交的所有图片合并为一份完整会话内容。
 */
@Service
public class ScreenshotOcrService {

    public static final int MAX_IMAGES_PER_REQUEST = 5;

    private final IngestProperties properties;
    private final OcrEngineProvider ocrProvider;
    private final ChatScreenshotParser parser;

    public ScreenshotOcrService(IngestProperties properties,
                                OcrEngineProvider ocrProvider,
                                ChatScreenshotParser parser) {
        this.properties = properties;
        this.ocrProvider = ocrProvider;
        this.parser = parser;
    }

    public ScreenshotBatchOcrResponse analyzeBatch(List<MultipartFile> files) {
        List<ScreenshotOcrResult> items = analyzeImages(files);
        ScreenshotOcrResult merged = mergeResults(items);
        return new ScreenshotBatchOcrResponse(items, merged);
    }

    public List<ScreenshotOcrResult> analyzeImages(List<MultipartFile> files) {
        if (files == null || files.isEmpty()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "请先选择或粘贴需要识别的图片");
        }
        if (files.size() > MAX_IMAGES_PER_REQUEST) {
            throw new BizException(
                    ErrorCodes.BAD_REQUEST,
                    400,
                    "一次最多上传 " + MAX_IMAGES_PER_REQUEST + " 张图片");
        }

        long maxBytes = Math.max(1, properties.getMaxAttachmentMb()) * 1024L * 1024L;
        List<OcrEngineProvider.ImageInput> inputs = new ArrayList<>(files.size());
        for (MultipartFile file : files) {
            if (file == null || file.isEmpty()) {
                throw new BizException(ErrorCodes.BAD_REQUEST, 400, "存在空图片文件，请重新选择");
            }
            if (file.getSize() > maxBytes) {
                throw new BizException(
                        ErrorCodes.ATTACHMENT_TOO_LARGE,
                        413,
                        "图片「" + file.getOriginalFilename() + "」超过 " + properties.getMaxAttachmentMb() + " MB 限制，请压缩后重试");
            }
            validateImageFile(file);
            try {
                inputs.add(new OcrEngineProvider.ImageInput(file.getOriginalFilename(), file.getBytes()));
            } catch (IOException e) {
                throw new BizException(ErrorCodes.BAD_REQUEST, 400, "读取图片失败：" + file.getOriginalFilename());
            }
        }

        if (!ocrProvider.isAvailable()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "当前运行环境未启用本地图片文字识别引擎");
        }

        List<OcrDocument> docs = ocrProvider.recognizeBatch(inputs);
        List<ScreenshotOcrResult> results = new ArrayList<>(files.size());
        for (int i = 0; i < files.size(); i++) {
            MultipartFile file = files.get(i);
            OcrDocument doc = i < docs.size() ? docs.get(i) : OcrDocument.empty("未返回识别结果");
            results.add(parser.parse(i, file.getOriginalFilename(), file.getSize(), doc));
        }
        return results;
    }

    /**
     * 把单次提交中的所有图片识别结果合并归属到一起（作为一次完整提交内容）。
     */
    public ScreenshotOcrResult mergeResults(List<ScreenshotOcrResult> items) {
        if (items == null || items.isEmpty()) {
            return new ScreenshotOcrResult(
                    0, "", 0, false, false,
                    ChatScreenshotParser.CHAT_UNKNOWN, "未识别", null, null, List.of(),
                    "", "", List.of(), List.of("对话内容", "群聊/私聊类型", "群聊名称或私聊对象名称", "发言者"), "");
        }
        if (items.size() == 1) {
            return items.get(0);
        }

        long totalBytes = items.stream().mapToLong(ScreenshotOcrResult::sizeBytes).sum();
        boolean anyRecognized = items.stream().anyMatch(ScreenshotOcrResult::recognized);

        String chatType = ChatScreenshotParser.CHAT_UNKNOWN;
        String conversationName = null;
        String fallbackConversationName = null;
        Set<String> speakers = new LinkedHashSet<>();
        List<ScreenshotOcrResult.ChatTurn> mergedTurns = new ArrayList<>();
        List<String> dialogueChunks = new ArrayList<>();
        List<String> rawChunks = new ArrayList<>();

        for (ScreenshotOcrResult item : items) {
            if (ChatScreenshotParser.CHAT_GROUP.equals(item.chatType())) {
                chatType = ChatScreenshotParser.CHAT_GROUP;
            } else if (ChatScreenshotParser.CHAT_UNKNOWN.equals(chatType)
                    && ChatScreenshotParser.CHAT_PRIVATE.equals(item.chatType())) {
                chatType = ChatScreenshotParser.CHAT_PRIVATE;
            }
            if (item.conversationName() != null && !item.conversationName().isBlank()) {
                String candName = item.conversationName().trim();
                if (!ChatScreenshotParser.CHAT_UNKNOWN.equals(item.chatType())
                        && (conversationName == null || conversationName.isBlank())) {
                    conversationName = candName;
                } else if (fallbackConversationName == null) {
                    fallbackConversationName = candName;
                }
            }
            if (item.speakers() != null) {
                speakers.addAll(item.speakers());
            }
            if (item.sender() != null && !item.sender().isBlank()) {
                speakers.add(item.sender().trim());
            }
            if (item.messages() != null) {
                mergedTurns.addAll(item.messages());
            }
            if (item.dialogueContent() != null && !item.dialogueContent().isBlank()) {
                dialogueChunks.add(item.dialogueContent().trim());
            }
            if (item.rawText() != null && !item.rawText().isBlank()) {
                rawChunks.add(item.rawText().trim());
            }
        }

        if (conversationName == null || conversationName.isBlank()) {
            conversationName = fallbackConversationName;
        }
        long nonSelfSpeakers = speakers.stream().filter(s -> !"我".equals(s)).count();
        if (nonSelfSpeakers >= 2) {
            chatType = ChatScreenshotParser.CHAT_GROUP;
        }
        if (ChatScreenshotParser.CHAT_PRIVATE.equals(chatType)
                && speakers.isEmpty()
                && conversationName != null && !conversationName.isBlank()) {
            speakers.add(conversationName);
        }

        String primarySpeaker = speakers.stream()
                .filter(s -> !"我".equals(s))
                .findFirst()
                .orElse(speakers.isEmpty() ? null : speakers.iterator().next());

        String mergedDialogue = mergeWithOverlapRemoval(dialogueChunks);
        String mergedRaw = String.join("\n", rawChunks);

        List<String> missing = new ArrayList<>();
        if (mergedDialogue.isBlank() || mergedDialogue.length() < 2) {
            missing.add("对话内容");
        }
        if (ChatScreenshotParser.CHAT_UNKNOWN.equals(chatType)) {
            missing.add("群聊/私聊类型");
        }
        if (conversationName == null || conversationName.isBlank()) {
            missing.add("群聊名称或私聊对象名称");
        }
        if (primarySpeaker == null || primarySpeaker.isBlank()) {
            missing.add("发言者");
        }
        boolean complete = missing.isEmpty();

        StringBuilder summary = new StringBuilder();
        if (!ChatScreenshotParser.CHAT_UNKNOWN.equals(chatType)) {
            summary.append('[').append(ChatScreenshotParser.chatTypeLabel(chatType));
            if (conversationName != null && !conversationName.isBlank()) {
                summary.append(':').append(conversationName);
            }
            summary.append("] ");
        }
        summary.append(mergedDialogue);

        return new ScreenshotOcrResult(
                0,
                items.size() + " 张截图合并",
                totalBytes,
                anyRecognized,
                complete,
                chatType,
                ChatScreenshotParser.chatTypeLabel(chatType),
                conversationName,
                primarySpeaker,
                List.copyOf(speakers),
                mergedDialogue,
                mergedRaw,
                List.copyOf(mergedTurns),
                missing,
                summary.toString().trim());
    }

    /** 合并多张长截图正文，自动去除相邻截图首尾重复行 */
    private static String mergeWithOverlapRemoval(List<String> chunks) {
        if (chunks.isEmpty()) {
            return "";
        }
        List<String> resultLines = new ArrayList<>();
        for (String chunk : chunks) {
            List<String> lines = Arrays.stream(chunk.split("\\R"))
                    .map(String::trim)
                    .filter(s -> !s.isBlank())
                    .toList();
            if (lines.isEmpty()) continue;

            int overlap = findBoundaryOverlap(resultLines, lines);
            for (int i = overlap; i < lines.size(); i++) {
                resultLines.add(lines.get(i));
            }
        }
        return String.join("\n", resultLines);
    }

    private static int findBoundaryOverlap(List<String> existing, List<String> next) {
        int maxCheck = Math.min(4, Math.min(existing.size(), next.size()));
        for (int len = maxCheck; len >= 1; len--) {
            boolean match = true;
            for (int i = 0; i < len; i++) {
                String a = existing.get(existing.size() - len + i);
                String b = next.get(i);
                if (!a.equals(b)) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return len;
            }
        }
        return 0;
    }

    public static boolean isImageFile(MultipartFile file) {
        if (file == null) return false;
        String ct = file.getContentType();
        if (ct != null && ct.toLowerCase(Locale.ROOT).startsWith("image/")) {
            return true;
        }
        String name = file.getOriginalFilename();
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".webp") || lower.endsWith(".bmp") || lower.endsWith(".gif");
    }

    private static void validateImageFile(MultipartFile file) {
        if (!isImageFile(file)) {
            throw new BizException(
                    ErrorCodes.BAD_REQUEST,
                    400,
                    "文件「" + file.getOriginalFilename() + "」不是支持的图片格式（支持 PNG/JPG/WEBP/BMP）");
        }
    }
}
