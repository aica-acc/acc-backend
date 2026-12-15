package com.assistant.acc.service.file;

import com.assistant.acc.domain.file.GenerateFilePath;
import com.assistant.acc.domain.project.promotion.GeneratedAsset;
import com.assistant.acc.mapper.file.GenerateFilePathMapper;
import com.assistant.acc.mapper.project.promotion.GeneratedAssetMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.List;

import com.assistant.acc.domain.file.GenerateFilePath;

@Service
@RequiredArgsConstructor
public class FileStorageService {

    @Value("${react.base-path}")
    private String baseDir;

    private final GeneratedAssetMapper generatedAssetMapper;
    private final GenerateFilePathMapper generateFilePathMapper;
    // AI 결과는 공유 볼륨 경로가 아니라 AI 내부 파일 API 로 받는다 (#21)
    private final AiPromotionFiles aiFiles;
    private ObjectProvider<R2ObjectStore> r2ObjectStore;

    @Autowired
    void setR2ObjectStore(ObjectProvider<R2ObjectStore> r2ObjectStore) {
        this.r2ObjectStore = r2ObjectStore;
    }

    /**
     * AI 결과를 받아 dest 에 저장하고 AI 쪽 원본을 지운다 (이동). 지우기에 실패하면 받은 파일도 지운다.
     */
    private void moveFromAi(String promotionType, String batch, String filename, File dest, String missingMessage) {
        if (!aiFiles.download(promotionType, batch, filename, dest.toPath())) {
            throw new IllegalStateException(missingMessage + promotionType + "/" + filename);
        }
        System.out.println("✅ 파일 복사 성공: " + dest.getAbsolutePath());
        try {
            aiFiles.delete(promotionType, batch, filename);
        } catch (RuntimeException e) {
            // ⚠️ 롤백: 복사된 파일도 삭제하고 예외 던지기
            dest.delete();
            throw new RuntimeException("원본 파일 삭제 실패, 전체 작업 롤백: " + promotionType + "/" + filename, e);
        }
        System.out.println("✅ 원본 파일 삭제 성공, 이동 완료: " + promotionType + "/" + filename);
    }

    public void saveGeneratedPosterImage(
            String memberNo,
            Integer projectNo,
            String filename,
            Integer promptNo,
            Integer promotionNo,
            String promotionType,
            String batch) {
        // ⭐ 1. React public 폴더의 저장 경로 정의
        String targetDir = Paths.get(
                baseDir,
                "public",
                "data",
                "promotion",
                memberNo,
                projectNo.toString(),
                promotionType).toString();

        File dir = new File(targetDir);
        if (!dir.exists()) {
            dir.mkdirs(); // 구조 전체 자동 생성
        }

        // ⭐ 2. AI 결과 이동 (받기 + 원본 삭제, 실패 시 롤백)
        File dest = new File(Paths.get(targetDir, filename).toString());
        moveFromAi(promotionType, batch, filename, dest, "원본 이미지 파일이 존재하지 않습니다: ");
        uploadToR2(memberNo, projectNo, promotionType, filename, dest.toPath());

        // ⭐ 3. generated_asset DB 저장
        GeneratedAsset asset = GeneratedAsset.builder()
                .promotionNo(promotionNo)
                .promptNo(promptNo)
                .isMain(0) // 기본은 0
                .generateAssetType(promotionType) // 타입 저장
                .createdAt(LocalDateTime.now())
                .build();

        generatedAssetMapper.AssetInsert(asset);
        Integer generatedAssetNo = asset.getGeneratedAssetNo();

        // ⭐ 4. generate_file_path DB 저장
        String dbPath = "/data/promotion/" + memberNo + "/" + projectNo + "/" + promotionType + "/" + filename;

        GenerateFilePath path = GenerateFilePath.builder()
                .generatedAssetNo(generatedAssetNo)
                .filePath(dbPath)
                .fileName(filename)
                .extension("png")
                .build();

        generateFilePathMapper.FilePathInsert(path);
    }

    public void overwritePosterImage(
            String memberNo,
            Integer projectNo,
            String newFilename,
            String oldFilename,
            String promotionType,
            String batch) {

        String targetDir = Paths.get(
                baseDir,
                "public",
                "data",
                "promotion",
                memberNo,
                projectNo.toString(),
                promotionType).toString();

        // 경로 보장
        File dir = new File(targetDir);
        if (!dir.exists()) {
            dir.mkdirs();
        }

        /* ⭐ (1) 기존 파일 삭제 */
        File oldFile = new File(targetDir + File.separator + oldFilename);
        if (oldFile.exists() && !oldFile.delete()) {
            System.out.println("⚠️ 기존 파일 삭제 실패: " + oldFile.getAbsolutePath());
        }

        /* ⭐ (2) AI 에서 새 파일 이동 + 롤백 */
        File dest = new File(targetDir + File.separator + newFilename);
        moveFromAi(promotionType, batch, newFilename, dest, "재생성된 이미지 파일이 존재하지 않습니다: ");
        uploadToR2(memberNo, projectNo, promotionType, newFilename, dest.toPath());
    }

    /**
     * DB가 가리키는 이미지가 로컬 저장소 또는 R2에 모두 있는지 확인한다.
     * 데모 샘플은 DB 경로의 회원 번호(M000002)와 실제 소유자(M000001)가 다를 수 있어,
     * 소유자 번호로 로컬 경로를 조립하지 않고 저장된 파일 경로를 기준으로 확인한다.
     */
    public boolean checkFilesExistInStorage(Integer projectNo, String promotionType) {
        List<GeneratedAsset> assets = generatedAssetMapper.selectByProjectAndType(projectNo, promotionType);

        if (assets == null || assets.size() < 4) {
            return false;
        }

        R2ObjectStore r2 = r2ObjectStore == null ? null : r2ObjectStore.getIfAvailable();
        Path localRoot = Paths.get(baseDir, "public", "data", "promotion").normalize();
        int found = 0;
        for (GeneratedAsset asset : assets) {
            List<GenerateFilePath> paths = generateFilePathMapper.FilePathSelects(asset.getGeneratedAssetNo());
            boolean exists = false;
            if (paths != null) {
                for (GenerateFilePath file : paths) {
                    String relativePath = relativePromotionPath(file.getFilePath());
                    if (relativePath == null) {
                        continue;
                    }

                    Path localFile = localRoot.resolve(relativePath).normalize();
                    if (localFile.startsWith(localRoot) && Files.isRegularFile(localFile)) {
                        exists = true;
                        break;
                    }
                    if (r2 != null && r2.exists(relativePath)) {
                        exists = true;
                        break;
                    }
                }
            }
            if (exists && ++found >= 4) {
                return true;
            }
        }

        return false;
    }

    private String relativePromotionPath(String storedPath) {
        if (storedPath == null || storedPath.isBlank()) {
            return null;
        }
        String normalized = storedPath.replace('\\', '/').replaceAll("^/+", "");
        String prefix = "data/promotion/";
        if (!normalized.startsWith(prefix)) {
            return null;
        }
        String relative = normalized.substring(prefix.length());
        if (relative.isBlank() || relative.contains("../")) {
            return null;
        }
        return relative;
    }

    /**
     * AI 폴더에서 React public으로 파일만 복사 (DB 저장 없음)
     */
    public void copyExistingFilesToReact(String memberNo, Integer projectNo, String promotionType) {
        String batch = AiPromotionFiles.batchOf(memberNo, projectNo);
        List<String> files = aiFiles.list(promotionType, batch);

        if (files.isEmpty()) {
            throw new IllegalStateException("AI 폴더에 파일이 없습니다: " + promotionType + "/" + batch);
        }

        System.out.println("🔄 [파일 복사 모드] AI → React public 복사 시작...");

        String targetDir = Paths.get(
                baseDir,
                "public",
                "data",
                "promotion",
                memberNo,
                projectNo.toString(),
                promotionType
        ).toString();
        new File(targetDir).mkdirs();

        for (String filename : files) {
            System.out.println("  📋 파일 복사 시작: " + filename);
            Path destination = Paths.get(targetDir, filename);
            if (!aiFiles.download(promotionType, batch, filename, destination)) {
                System.out.println("  ⚠️ AI 파일 없음: " + promotionType + "/" + filename);
            } else {
                uploadToR2(memberNo, projectNo, promotionType, filename, destination);
            }
        }

        System.out.println("✅ [파일 복사 완료] " + files.size() + "개 파일이 React public으로 복사되었습니다.");
    }

    private void uploadToR2(String memberNo, Integer projectNo, String type, String filename, Path file) {
        R2ObjectStore store = r2ObjectStore == null ? null : r2ObjectStore.getIfAvailable();
        if (store != null) {
            store.upload(memberNo + "/" + projectNo + "/" + type + "/" + filename, file);
        }
    }
}
