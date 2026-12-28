package com.hope.chufala.service.impl;

import cn.hutool.core.lang.Snowflake;
import cn.hutool.core.util.IdUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.hope.chufala.common.exception.ResourceNotFoundException;
import com.hope.chufala.mapper.AiConversationMapper;
import com.hope.chufala.mapper.AiMessageMapper;
import com.hope.chufala.mapper.AttachmentMapper;
import com.hope.chufala.model.entity.Attachment;
import com.hope.chufala.model.vo.AttractionPhotoVO;
import com.hope.chufala.mapper.HotelBookingRequestMapper;
import com.hope.chufala.mapper.PlanHistoryMapper;
import com.hope.chufala.model.vo.TripProposal;
import com.hope.chufala.mapper.SpringAiChatMemoryMapper;
import com.hope.chufala.infra.stream.ChatStreamManager;
import com.hope.chufala.model.entity.SpringAiChatMemory;
import com.hope.chufala.model.vo.HotelBookingDraftVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Collections;
import com.hope.chufala.model.entity.AiConversation;
import com.hope.chufala.model.entity.AiMessage;
import com.hope.chufala.service.IAiConversationService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI 会话与消息服务实现。
 *
 * <p>会话/消息 ID 由 Hutool Snowflake 生成（非自增）；会话采用逻辑删除
 * （is_deleted），且所有读写都带 userId 条件，从 SQL 层保证越权不可达。
 *
 * @author 谢光湘
 */
@Service
public class AiConversationServiceImpl implements IAiConversationService {

    @Autowired
    private AiConversationMapper aiConversationMapper;
    @Autowired
    private AiMessageMapper aiMessageMapper;
    @Autowired
    private AttachmentMapper attachments;
    @Autowired
    private HotelBookingRequestMapper bookings;
    @Autowired
    private PlanHistoryMapper trips;
    @Autowired
    private SpringAiChatMemoryMapper memory;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private ChatStreamManager streams;


    /**
     * 新建会话并写入首条用户消息（同一事务）。
     *
     * <p>会话标题取首条消息前 13 个字符，超出则截断加省略号。
     *
     * @param userId  用户 ID
     * @param message 首条用户消息
     * @return 含 conversationId 与 messageId 的映射
     */
    @Override
    @Transactional
    public Map<String, Long> createConversationAndSaveFirstMessage(Long userId, String message) {
        //生成会话ID
        Snowflake snowflake = IdUtil.getSnowflake();
        Long conversationId = snowflake.nextId();
        String title = null;
        if (message.length()<=13){
            title = message;
        }else{
            title = message.substring(0,13)+"...";
        }
        //存储新会话
        AiConversation aiConversation = new AiConversation();
        aiConversation.setId(conversationId);
        aiConversation.setUserId(userId);
        aiConversation.setTitle(title);
        aiConversation.setCreateTime(LocalDateTime.now());
        aiConversationMapper.insert(aiConversation);
        //生成消息ID
        Long messageId = snowflake.nextId();
        //存储第一条消息
        AiMessage aiMessage = new AiMessage();
        aiMessage.setId(messageId);
        aiMessage.setConversationId(conversationId);
        aiMessage.setRole("user");
        aiMessage.setContent(message);
        aiMessage.setCreateTime(LocalDateTime.now());
        //TODO:对于数据库插入异常进行处理
        aiMessageMapper.insert(aiMessage);
        //返回会话ID和消息ID
        return Map.of("conversationId",conversationId,"messageId",messageId);
    }

    /**
     * 保存一条消息。
     *
     * @param conversationId 会话 ID
     * @param role           消息角色
     * @param content        消息内容
     * @return 新消息 ID
     */
    @Override
    public Long saveMessage(String conversationId, String role, String content) {
        AiMessage aiMessage = new AiMessage();
        Snowflake snowflake = IdUtil.getSnowflake();
        Long messageId = snowflake.nextId();
        aiMessage.setId(messageId);
        aiMessage.setConversationId(Long.valueOf(conversationId));
        aiMessage.setRole(role);
        aiMessage.setContent(content);
        aiMessage.setCreateTime(LocalDateTime.now());
        aiMessageMapper.insert(aiMessage);
        return messageId;
    }


    /**
     * 创建助手消息草稿（内容为空，待流式补全）。
     *
     * @param conversationId 会话 ID
     * @return 消息 ID（字符串形式）
     */
    @Override
    public String createAssistantMessageDraft(String conversationId) {
        Snowflake snowflake = IdUtil.getSnowflake();
        String messageId = String.valueOf(snowflake.nextId());
        AiMessage draft = new AiMessage();
        draft.setId(Long.valueOf(messageId));
        draft.setConversationId(Long.valueOf(conversationId));
        draft.setRole("assistant");
        draft.setContent("");
        draft.setGenerationStatus("GENERATING");
        draft.setCreateTime(LocalDateTime.now());
        aiMessageMapper.insert(draft);

        return messageId;
    }

    /**
     * 更新助手消息内容。
     *
     * @param messageId  消息 ID
     * @param content    最新内容
     * @param isComplete 是否已生成完毕
     */
    @Override
    public void updateAssistantMessageContent(String messageId, String content, boolean isComplete) {
        finish(messageId, content, isComplete ? "COMPLETED" : "FAILED");
    }

    /** 助手的图片附件只保存平台原图和对应景点名，与正文一起提交。 */
    @Override
    @Transactional
    public void completeWithPhotos(String messageId, String content, List<AttractionPhotoVO> photos) {
        if (photos.size() > AttractionPhotoVO.LIMIT) throw new IllegalArgumentException("配图超限");
        finish(messageId, content, "COMPLETED");
        for (var photo : photos) {
            if (!photo.valid()) throw new IllegalArgumentException("配图无效");
            var row = new Attachment();
            row.setId(IdUtil.getSnowflake().nextId());
            row.setMessageId(Long.valueOf(messageId));
            row.setFileType("image");
            row.setFileName(photo.name());
            row.setFileUrl(photo.url());
            if (attachments.insert(row) != 1) throw new IllegalStateException("未保存配图");
        }
    }

    @Override
    public void cancelAssistantMessage(String messageId, String content) {
        finish(messageId, content, "CANCELLED");
    }

    @Override
    public void savePartial(String messageId, String content) {
        if (aiMessageMapper.update(null, new UpdateWrapper<AiMessage>().eq("id", Long.valueOf(messageId))
                .eq("role", "assistant").eq("generation_status", "GENERATING").set("content", content)) != 1) {
            throw new IllegalStateException("消息已结束");
        }
    }

    @Override
    public List<AiMessage> recent(Long conversationId, Long userId) {
        requireConversationOwner(conversationId, userId);
        var rows = aiMessageMapper.selectList(new QueryWrapper<AiMessage>().eq("conversation_id", conversationId)
                .orderByDesc("create_time", "id").last("LIMIT 48"));
        Collections.reverse(rows);
        return rows;
    }

    private void finish(String messageId, String content, String status) {
        var change = new UpdateWrapper<AiMessage>().eq("id", Long.valueOf(messageId))
                .eq("role", "assistant").eq("generation_status", "GENERATING")
                .set("content", content).set("generation_status", status);
        if (aiMessageMapper.update(null, change) != 1) throw new IllegalStateException("消息已结束");
    }

    @Scheduled(fixedDelay = 60000)
    public void expireInterruptedMessages() {
        for (var message : aiMessageMapper.selectList(new QueryWrapper<AiMessage>()
                .eq("generation_status", "GENERATING").lt("create_time", LocalDateTime.now().minusMinutes(6))
                .last("LIMIT 100"))) {
            if (aiMessageMapper.update(null, new UpdateWrapper<AiMessage>().eq("id", message.getId())
                    .eq("generation_status", "GENERATING").set("generation_status", "FAILED")) == 1) {
                streams.interrupted(message.getId().toString());
            }
        }
    }


    /**
     * 查询用户的全部未删除会话（按下单时间倒序）。
     *
     * @param userId 用户 ID
     * @return 会话列表
     */
    @Override
    public List<AiConversation> getConversationListByUserId(Long userId) {
        QueryWrapper<AiConversation> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("user_id", userId).eq("is_deleted", 0);
        queryWrapper.orderByDesc("create_time");
        return aiConversationMapper.selectList(queryWrapper);
    }

    /**
     * 逻辑删除会话（同时校验归属，影响行数不为 1 即视为不存在）。
     *
     * @param id     会话 ID
     * @param userId 用户 ID
     */
    @Override
    @Transactional
    public void deleteConversationById(Long id, Long userId) {
        UpdateWrapper<AiConversation> updateWrapper = new UpdateWrapper<>();
        updateWrapper.eq("id", id).eq("user_id", userId).eq("is_deleted", 0).set("is_deleted", 1);
        if (aiConversationMapper.update(null, updateWrapper) != 1) {
            throw new ResourceNotFoundException("会话不存在");
        }
        memory.delete(new QueryWrapper<SpringAiChatMemory>()
                .eq("conversation_id", id.toString()));
        for (var row : aiMessageMapper.selectList(new QueryWrapper<AiMessage>()
                .select("id").eq("conversation_id", id).eq("role", "assistant")
                .gt("create_time", LocalDateTime.now().minusHours(3)))) {
            streams.forget(row.getId().toString());
        }
    }

    /**
     * 查询会话下的全部消息（按创建时间升序）。
     *
     * @param id     会话 ID
     * @param userId 用户 ID
     * @return 消息列表
     */
    @Override
    public List<AiMessage> getConversationById(Long id, Long userId) {
        requireConversationOwner(id, userId);
        QueryWrapper<AiMessage> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("conversation_id", id);
        queryWrapper.orderByAsc("create_time", "id");
        var messages = aiMessageMapper.selectList(queryWrapper);
        var index = new HashMap<Long, AiMessage>();
        for (var message : messages) index.put(message.getId(), message);
        // 只查本会话已完成的助手消息，排除用户上传附件。按写入顺序恢复，不依赖流的有效期。
        var ids = messages.stream().filter(m -> "assistant".equals(m.getRole())
                && "COMPLETED".equals(m.getGenerationStatus())).map(AiMessage::getId).toList();
        if (!ids.isEmpty()) {
            for (var row : attachments.selectList(new QueryWrapper<Attachment>().in("message_id", ids)
                    .eq("file_type", "image").orderByAsc("id"))) {
                var photo = new AttractionPhotoVO(row.getFileName(), row.getFileUrl());
                if (!photo.valid()) continue;
                var message = index.get(row.getMessageId());
                if (message.getPhotos() == null) message.setPhotos(new ArrayList<>());
                if (message.getPhotos().size() < AttractionPhotoVO.LIMIT) message.getPhotos().add(photo);
            }
        }
        var cutoff = LocalDateTime.now().minusHours(3);
        var recent = messages.stream().filter(m -> "assistant".equals(m.getRole())
                && m.getCreateTime() != null && m.getCreateTime().isAfter(cutoff)).toList();
        if (!recent.isEmpty()) {
            var progress = streams.recentProgress(userId, id, recent.stream().map(m -> m.getId().toString()).toList());
            for (var message : recent) message.setProgress(progress.get(message.getId().toString()));
        }
        for (var row : trips.proposals(id, userId)) {
            var message = index.get(row.messageId());
            if (message != null) message.setProposal(TripProposal.from(row, json));
        }
        for (var card : bookings.cards(userId, id)) {
            var message = index.get(card.messageId());
            if (message == null) continue;
            try {
                var draft = json.readValue(card.summary(), HotelBookingDraftVO.class);
                if (message.getDrafts() == null) message.setDrafts(new ArrayList<>());
                message.getDrafts().add(new AiMessage.Card(draft, card.orderId()));
            } catch (JsonProcessingException ex) {
                throw new IllegalStateException("报价摘要无效", ex);
            }
        }
        return messages;
    }

    /**
     * 校验会话归属，不存在或非本人所属时抛 ResourceNotFoundException。
     *
     * @param conversationId 会话 ID
     * @param userId         用户 ID
     */
    @Override
    public void requireConversationOwner(Long conversationId, Long userId) {
        QueryWrapper<AiConversation> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("id", conversationId).eq("user_id", userId).eq("is_deleted", 0);
        AiConversation aiConversation = aiConversationMapper.selectOne(queryWrapper);
        if (aiConversation == null) {
            throw new ResourceNotFoundException("会话不存在");
        }
    }
}
