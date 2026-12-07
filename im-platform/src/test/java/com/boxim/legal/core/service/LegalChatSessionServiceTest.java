package com.boxim.legal.core.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.boxim.legal.api.domain.vo.ContractVO;
import com.boxim.legal.chat.feign.LegalChatGateway;
import com.boxim.legal.core.constants.LegalConstants;
import com.boxim.legal.core.domain.entity.LegalChatSession;
import com.boxim.legal.core.domain.model.ParsedDocument;
import com.boxim.legal.core.mapper.LegalChatSessionMapper;
import com.bx.implatform.config.props.StorageProperties;
import com.bx.implatform.entity.FileInfo;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.ContractMapper;
import com.bx.implatform.mapper.FileInfoMapper;
import com.bx.implatform.mapper.HouseMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.thirdparty.storage.FileStorageAPI;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class LegalChatSessionServiceTest {
    private static final String URL = "http://oss.local/box-im/file/20261111/lease.pdf";

    private final LegalChatSessionMapper sessions = mock(LegalChatSessionMapper.class);
    private final LegalChatGateway chat = mock(LegalChatGateway.class);
    private final UserMapper users = mock(UserMapper.class);
    private final FileInfoMapper fileInfos = mock(FileInfoMapper.class);
    private final FileStorageAPI storage = mock(FileStorageAPI.class);
    private final LegalDocumentParsingService parser = mock(LegalDocumentParsingService.class);
    private final LegalContractService contracts = mock(LegalContractService.class);
    private final StorageProperties storageProperties = new StorageProperties();
    private final LegalChatSessionService service;

    LegalChatSessionServiceTest() {
        storageProperties.setFilePath("file");
        service = new LegalChatSessionService(sessions, chat, mock(ContractMapper.class), mock(HouseMapper.class),
                users, fileInfos, storage, storageProperties, parser, contracts, new ObjectMapper());
    }

    @Test
    void reviewsPdfSentInTheChatUnderTheSessionConversation() {
        when(chat.fileMessage(10L, 20L, 5L)).thenReturn(fileMessage("lease.pdf", URL));
        when(fileInfos.selectOne(any())).thenReturn(new FileInfo());
        when(storage.resolveObjectKey(URL)).thenReturn("file/20261111/lease.pdf");
        when(storage.getObject("file/20261111/lease.pdf")).thenReturn(new byte[]{1, 2, 3});
        ParsedDocument parsed = new ParsedDocument("PDF", 1, "PAGE", "text", List.of());
        when(parser.parse("lease.pdf", new byte[]{1, 2, 3})).thenReturn(parsed);
        when(contracts.registerParsed(eq(10L), eq(99L), anyString(), anyString(), anyString(), eq(parsed)))
                .thenReturn(new ContractVO());

        service.registerChatFile(10L, session(), 5L);

        verify(contracts).registerParsed(eq(10L), eq(99L), eq("file/20261111/lease.pdf"), eq("lease.pdf"),
                anyString(), eq(parsed));
    }

    @Test
    void refusesFileUrlsThePlatformDidNotStore() {
        // A crafted message could point at another user's object in the same bucket.
        when(chat.fileMessage(10L, 20L, 5L)).thenReturn(fileMessage("lease.pdf",
                "http://oss.local/box-im/contract/other-tenant.pdf"));

        assertThatThrownBy(() -> service.registerChatFile(10L, session(), 5L)).isInstanceOf(GlobalException.class);
        verify(storage, never()).getObject(anyString());
    }

    @Test
    void refusesStoredObjectsOutsideTheChatFileDirectory() {
        when(chat.fileMessage(10L, 20L, 5L)).thenReturn(fileMessage("lease.pdf", URL));
        when(fileInfos.selectOne(any())).thenReturn(new FileInfo());
        when(storage.resolveObjectKey(URL)).thenReturn("contract/20261111/lease.pdf");

        assertThatThrownBy(() -> service.registerChatFile(10L, session(), 5L)).isInstanceOf(GlobalException.class);
        verify(storage, never()).getObject(anyString());
    }

    @Test
    void onlyPdfAndDocxFilesAreListedOrReviewed() {
        when(chat.fileMessages(10L, 20L, 50)).thenReturn(List.of(fileMessage("photo.zip", URL),
                fileMessage("租房合同.DOCX", URL), message(2, "not json")));
        when(chat.fileMessage(10L, 20L, 5L)).thenReturn(fileMessage("photo.zip", URL));

        assertThat(service.files(10L, session())).singleElement()
                .satisfies(file -> {
                    assertThat(file.name()).isEqualTo("租房合同.DOCX");
                    assertThat(file.fromSelf()).isFalse();
                });
        assertThatThrownBy(() -> service.registerChatFile(10L, session(), 5L)).isInstanceOf(GlobalException.class);
    }

    @Test
    void chatOnlyReviewRegistersAPlaceholderInsteadOfAContract() {
        when(contracts.registerParsed(eq(10L), eq(99L), anyString(), anyString(), anyString(), any()))
                .thenReturn(new ContractVO());

        service.registerChatOnly(10L, session());

        ArgumentCaptor<ParsedDocument> parsed = ArgumentCaptor.forClass(ParsedDocument.class);
        verify(contracts).registerParsed(eq(10L), eq(99L), anyString(), anyString(), anyString(), parsed.capture());
        assertThat(parsed.getValue().documentType()).isEqualTo(LegalConstants.DOCUMENT_CHAT_ONLY);
    }

    @Test
    void newMessagesAreCountedFromTheLastAnalysis() {
        LegalChatSession session = session();
        when(chat.countAfter(10L, 20L, 0L)).thenReturn(40L);
        assertThat(service.newMessages(10L, session)).isEqualTo(40L);

        when(chat.latestSeq(10L, 20L)).thenReturn(57L);
        service.markAnalyzed(10L, session);
        when(chat.countAfter(10L, 20L, 57L)).thenReturn(3L);

        assertThat(session.getAnalyzedSeq()).isEqualTo(57L);
        assertThat(service.newMessages(10L, session)).isEqualTo(3L);
        verify(sessions).updateById(session);
    }

    @Test
    void cannotOpenAnAssistantSessionWithYourself() {
        assertThatThrownBy(() -> service.open(10L, 10L)).isInstanceOf(GlobalException.class);
        verify(sessions, never()).insert(any(LegalChatSession.class));
    }

    private LegalChatSession session() {
        LegalChatSession session = new LegalChatSession();
        session.setId(99L);
        session.setTenantId(10L);
        session.setLandlordId(20L);
        return session;
    }

    private PrivateMessage fileMessage(String name, String url) {
        return message(2, "{\"name\":\"" + name + "\",\"size\":2048,\"url\":\"" + url + "\"}");
    }

    private PrivateMessage message(int type, String content) {
        PrivateMessage message = new PrivateMessage();
        message.setId(5L);
        message.setSendId(20L);
        message.setType(type);
        message.setContent(content);
        message.setSendTime(new Date());
        return message;
    }
}
