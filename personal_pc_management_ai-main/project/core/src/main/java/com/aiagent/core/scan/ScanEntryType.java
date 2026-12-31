package com.aiagent.core.scan;

/** 탐색 항목의 유형. LINK는 다른 위치를 가리키는 심볼릭 링크·접합점이며 따라가지 않는다. UNKNOWN은 유형을 확인하지 못한 항목이다. */
public enum ScanEntryType {
    FILE, DIRECTORY, LINK, UNKNOWN
}
