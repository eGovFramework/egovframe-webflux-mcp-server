package com.example.webflux.util;

/**
 * 문서에서 임베딩할 본문을 얻지 못했을 때 던지는 예외.
 *
 * 추출된 텍스트가 없거나(스캔 이미지로만 된 PDF 등), 본문이 짧아 청크가 하나도 만들어지지 않은 경우다.
 * 정상 응답으로 끝내면 클라이언트 화면과 LLM 이 적재에 성공한 것으로 알게 된다.
 */
public class NoEmbeddableContentException extends RuntimeException {

    public NoEmbeddableContentException(String message) {
        super(message);
    }
}
