package com.boxim.legal.core.domain.model;

public record ParsedBlock(int blockIndex, Integer pageNumber, int paragraphIndex,
                          String locatorPrecision, String heading, String text,
                          int charStart, int charEnd) {
}
