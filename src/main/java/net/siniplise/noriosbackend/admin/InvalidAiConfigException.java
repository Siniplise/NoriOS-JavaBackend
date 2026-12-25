package net.siniplise.noriosbackend.admin;

import java.util.List;

/** 管理页 AI/TTS 配置提交校验失败；errors 逐条列出问题字段与原因（中文，直接给页面显示）。 */
public class InvalidAiConfigException extends RuntimeException {

    private final List<String> errors;

    public InvalidAiConfigException(List<String> errors) {
        super("配置校验失败：" + String.join("；", errors));
        this.errors = List.copyOf(errors);
    }

    public List<String> errors() {
        return errors;
    }
}
