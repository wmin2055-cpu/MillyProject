package com.mailops.demo.render;

import org.springframework.stereotype.Component;

import java.util.List;

/** Spring 包装，对外暴露唯一渲染入口。 */
@Component
public class MailRenderer {

    private final MailRendererImpl impl = new MailRendererImpl();

    public record Result(String html, List<String> warnings) {}

    public Result render(List<MailRendererImpl.MailBlock> blocks) {
        MailRendererImpl.Result r = impl.render(blocks);
        return new Result(r.html(), r.warnings());
    }
}