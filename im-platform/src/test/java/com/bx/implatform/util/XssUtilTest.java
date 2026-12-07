package com.bx.implatform.util;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Random;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XssUtilTest {

    private static final String[] FRAGMENTS = {"<SCRIPT>", "<script src=x>", "alert (", "Prompt(", "document.cookie",
            "LOCATION.HREF", "window.Location", "onError(", "eval(", "window.open (", "innerHTML", "onclick(",
            "onMouseOver(", "onsubmit(", "onload(", "onfocus(", "onblur(", "onkeyup(", "onkeydown(", "onkeypress(",
            "onmouseout(", "SRC=", "href=", "style=", "background=", "expression(", "XMLHttpRequest(",
            "ActiveXObject(", "<IFRAME", "document.write(", "document.writeln(", "setTimeout(", "setInterval(",
            "onreadystatechange(", "appendChild(", "createTextNode(", "createElement(", "getElementsByTagName(",
            "getElementsByClassName(", "querySelector(", "querySelectorAll(", "document.location",
            "document.body.innerHTML", "document.forms", "document.images", "document.links", "document.URL",
            "document.domain", "document.referrer", "history.back(", "hello", "你好", "b:1731222333444555666",
            "{\"recvId\":12,\"content\":\"x\",\"type\":0}", "evaluate", "window", "on load", "src", "İframe", " "};

    @Test
    void prefilterNeverChangesTheRegexResult() throws Exception {
        Field f = XssUtil.class.getDeclaredField("XSS_PATTERN");
        f.setAccessible(true);
        Pattern raw = Pattern.compile((String) f.get(null));
        Random random = new Random(42);
        for (int i = 0; i < 20000; i++) {
            StringBuilder sb = new StringBuilder();
            int parts = 1 + random.nextInt(4);
            for (int p = 0; p < parts; p++) {
                String frag = FRAGMENTS[random.nextInt(FRAGMENTS.length)];
                if (random.nextInt(3) == 0 && frag.length() > 2) {
                    int cut = 1 + random.nextInt(frag.length() - 1);
                    frag = frag.substring(0, cut) + (random.nextBoolean() ? " " : "") + frag.substring(cut);
                }
                sb.append(frag);
            }
            String s = sb.toString();
            assertEquals(raw.matcher(s).find(), XssUtil.checkXss(s), s);
        }
    }

    @Test
    void commonCases() {
        assertFalse(XssUtil.checkXss("{\"recvId\":12,\"content\":\"b:1731222333444555666\",\"type\":0}"));
        assertTrue(XssUtil.checkXss("<script>alert(1)</script>"));
        assertTrue(XssUtil.checkXss("<img SRC=x onerror(alert)>"));
        assertFalse(XssUtil.checkXss(null));
    }
}
