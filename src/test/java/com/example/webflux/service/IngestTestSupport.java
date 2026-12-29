package com.example.webflux.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.function.Consumer;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.springaicommunity.mcp.context.McpAsyncRequestContext;

import reactor.core.publisher.Mono;

final class IngestTestSupport {

    private IngestTestSupport() {}

    @SuppressWarnings("unchecked")
    static McpAsyncRequestContext context() {
        McpAsyncRequestContext ctx = mock(McpAsyncRequestContext.class);
        when(ctx.progress(any(Consumer.class))).thenReturn(Mono.empty());
        when(ctx.sampleEnabled()).thenReturn(Mono.just(false));
        return ctx;
    }

    static String pdf(String... pages) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PDDocument pdf = new PDDocument()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (String text : pages) {
                PDPage page = new PDPage();
                pdf.addPage(page);
                if (text.isEmpty()) continue;
                try (PDPageContentStream stream = new PDPageContentStream(pdf, page)) {
                    stream.beginText();
                    stream.setFont(font, 12);
                    stream.newLineAtOffset(50, 700);
                    stream.showText(text);
                    stream.endText();
                }
            }
            pdf.save(bytes);
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }
}
