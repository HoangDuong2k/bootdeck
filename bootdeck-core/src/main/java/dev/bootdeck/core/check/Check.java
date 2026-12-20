package dev.bootdeck.core.check;

import dev.bootdeck.core.model.Finding;

import java.util.List;

/** Một nhóm luật. Mỗi lần quét, các nhóm chạy song song trên virtual thread. */
public interface Check {

    /** Tên ngắn để báo lỗi khi chính luật gặp sự cố. */
    String name();

    List<Finding> run(CheckContext ctx) throws Exception;
}
