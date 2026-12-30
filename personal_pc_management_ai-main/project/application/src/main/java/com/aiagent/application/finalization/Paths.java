package com.aiagent.application.finalization;

/** DB에 저장된 정규화 Windows 경로의 포함 관계. 파일 시스템에 접근하지 않는다. */
final class Paths {

    private Paths() {
    }

    /**
     * 상위 폴더의 경로를 구한다.
     *
     * @param path 절대 경로
     * @return 상위 경로. 드라이브 루트이면 null
     */
    static String parent(String path) {
        String trimmed = path.endsWith("\\") ? path.substring(0, path.length() - 1) : path;
        int separator = trimmed.lastIndexOf('\\');
        if (separator < 0) {
            return null;
        }
        String parent = trimmed.substring(0, separator);
        return parent.endsWith(":") ? parent + "\\" : parent;
    }

    /**
     * 한 경로가 다른 경로의 하위인지 확인한다. 같은 경로는 하위가 아니다.
     *
     * @param path     확인할 경로
     * @param ancestor 상위인지 확인할 경로
     * @return 하위 경로이면 true
     */
    static boolean isUnder(String path, String ancestor) {
        String prefix = ancestor.endsWith("\\") ? ancestor : ancestor + "\\";
        return path.length() > prefix.length() && path.startsWith(prefix);
    }
}
