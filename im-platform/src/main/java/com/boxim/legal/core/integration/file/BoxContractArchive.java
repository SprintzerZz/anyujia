package com.boxim.legal.core.integration.file;
import com.boxim.legal.core.service.ContractArchiveService;
import com.bx.implatform.thirdparty.storage.FileStorageAPI;
import com.bx.implatform.exception.GlobalException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

@Component
@RequiredArgsConstructor
public class BoxContractArchive implements ContractArchiveService {
    private final FileStorageAPI storage;
    @Override
    public String archive(MultipartFile file) {
        String object = storage.upload("legal-contract", file);
        if (object == null || object.isBlank()) throw new GlobalException("合同原件归档失败");
        return "legal-contract/" + object;
    }
}
