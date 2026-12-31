package com.aiagent.core.scan;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/** 경로가 있는 저장 장치를 식별한다. 드라이브 문자는 다른 장치에 다시 할당될 수 있으므로 식별값으로 쓰지 않는다. */
public final class VolumeIdentity {

    private VolumeIdentity() {
    }

    /**
     * 볼륨 일련번호와 드라이브 루트의 생성 시각으로 식별값을 만든다.
     * 일련번호만으로는 SUBST로 만든 드라이브를 구분할 수 없어 생성 시각을 함께 사용한다.
     *
     * @param path 존재하는 절대 경로
     * @return 식별값. 경로가 없거나 장치 정보를 읽을 수 없으면 null
     */
    public static String of(Path path) {
        try {
            Object serial = Files.getFileStore(path).getAttribute("volume:vsn");
            return serial + "@" + Files.readAttributes(path.getRoot(), BasicFileAttributes.class).creationTime();
        } catch (IOException | UnsupportedOperationException e) {
            return null;
        }
    }
}
