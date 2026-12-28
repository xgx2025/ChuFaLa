package com.hope.chufala.model.vo;

import java.util.regex.Pattern;

/** 只允许平台公共景点库中的原图对象，缩略参数由展示端固定生成。 */
public record AttractionPhotoVO(String name, String url) {
    public static final int PREVIEW = 3;
    public static final int LIMIT = 8;
    private static final Pattern OBJECT = Pattern.compile(
            "https://chufala\\.oss-cn-shenzhen\\.aliyuncs\\.com/"
                    + "[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}\\.(?i:jpe?g|png|webp)");

    public boolean valid() {
        return name != null && !name.isBlank() && name.length() <= 100
                && name.chars().noneMatch(Character::isISOControl)
                && url != null && OBJECT.matcher(url).matches();
    }
}
