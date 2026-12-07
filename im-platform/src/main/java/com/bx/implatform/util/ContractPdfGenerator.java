package com.bx.implatform.util;

import cn.hutool.core.util.StrUtil;
import com.bx.implatform.entity.Contract;
import com.bx.implatform.exception.GlobalException;
import lombok.extern.slf4j.Slf4j;
import org.apache.fontbox.ttf.TrueTypeCollection;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * 用 PDFBox 生成租赁合同PDF。PDFBox 不自带中文字体,需要服务器上有 TrueType 中文字体(ttf/ttc)
 */
@Slf4j
@Component
public class ContractPdfGenerator {

    private static final float MARGIN = 56;
    private static final float TITLE_SIZE = 20;
    private static final float HEADING_SIZE = 13;
    private static final float TEXT_SIZE = 11;
    private static final float LINE_HEIGHT_RATIO = 1.7f;
    private static final float SIGN_MAX_WIDTH = 160;
    private static final float SIGN_MAX_HEIGHT = 64;

    private static final List<String> FONT_CANDIDATES = List.of(
        "C:/Windows/Fonts/simhei.ttf",
        "C:/Windows/Fonts/simsun.ttc",
        "C:/Windows/Fonts/msyh.ttc",
        "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc",
        "/usr/share/fonts/wqy-microhei/wqy-microhei.ttc",
        "/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc",
        "/usr/share/fonts/wqy-zenhei/wqy-zenhei.ttc",
        "/System/Library/Fonts/STHeiti Light.ttc");

    @Value("${rent.contract.font-path:}")
    private String fontPath;

    public byte[] generate(Contract c, byte[] landlordSign, byte[] tenantSign, Date signTime) {
        List<Closeable> resources = new ArrayList<>();
        try (PDDocument doc = new PDDocument()) {
            PDFont font = loadFont(doc, resources);
            String signDate = new SimpleDateFormat("yyyy年MM月dd日").format(signTime);
            try (Writer w = new Writer(doc, font)) {
                w.centered("房屋租赁合同", TITLE_SIZE);
                w.gap(6);
                w.paragraph("合同编号:" + c.getContractNo(), TEXT_SIZE);
                w.paragraph("签订方式:本合同由双方通过盒子IM租房平台在线签署", TEXT_SIZE);
                w.gap(6);
                w.paragraph(String.format("甲方(出租方):%s    身份证号:%s    联系电话:%s", c.getLandlordName(),
                    c.getLandlordIdCard(), c.getLandlordPhone()), TEXT_SIZE);
                w.paragraph(String.format("乙方(承租方):%s    身份证号:%s    联系电话:%s", c.getTenantName(),
                    c.getTenantIdCard(), c.getTenantPhone()), TEXT_SIZE);
                w.gap(6);
                w.paragraph("根据《中华人民共和国民法典》及有关法律法规的规定,甲乙双方在平等、自愿、协商一致的基础上,"
                    + "就乙方承租甲方房屋事宜订立本合同,共同遵守。", TEXT_SIZE);
                w.heading("第一条 房屋基本情况");
                w.paragraph(String.format("甲方将位于%s的房屋出租给乙方使用,户型面积:%s。", c.getHouseAddress(),
                    c.getHouseLayout()), TEXT_SIZE);
                w.heading("第二条 租赁期限");
                w.paragraph(String.format("租赁期自%s起至%s止。", c.getStartDate(), c.getEndDate()), TEXT_SIZE);
                w.heading("第三条 租金及押金");
                w.paragraph(String.format("月租金为人民币%d元(大写:%s),付款方式:%s。", c.getRentPrice(),
                    toChineseAmount(c.getRentPrice()), c.getPayType()), TEXT_SIZE);
                w.paragraph(String.format("押金为人民币%d元(大写:%s)。租赁期满或合同解除后,乙方结清各项费用并交还房屋,"
                    + "甲方应无息退还押金。", c.getDeposit(), toChineseAmount(c.getDeposit())), TEXT_SIZE);
                w.heading("第四条 双方权利义务");
                w.paragraph("1. 甲方应保证房屋及附属设施安全可用,并负责房屋主体结构的维修。", TEXT_SIZE);
                w.paragraph("2. 乙方应合理使用房屋,未经甲方书面同意不得改变房屋结构和用途,不得转租。", TEXT_SIZE);
                w.paragraph("3. 租赁期间的水、电、燃气、网络、物业等费用,除双方另有约定外由乙方承担。", TEXT_SIZE);
                w.paragraph("4. 任何一方需提前解除合同的,应提前三十日通知对方,并按约定承担相应责任。", TEXT_SIZE);
                w.heading("第五条 补充条款");
                w.paragraph(StrUtil.isBlank(c.getTerms()) ? "无。" : c.getTerms(), TEXT_SIZE);
                w.heading("第六条 其他");
                w.paragraph("本合同自双方在线签署之日起生效。双方的电子签名与手写签名具有同等效力。因本合同发生争议的,"
                    + "双方应协商解决;协商不成的,可向房屋所在地人民法院提起诉讼。", TEXT_SIZE);
                w.gap(16);
                w.signatures(landlordSign, tenantSign, c.getLandlordName(), c.getTenantName(), signDate);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            log.error("生成合同PDF失败,合同编号:{}", c.getContractNo(), e);
            throw new GlobalException("合同生成失败,请稍后重试");
        } finally {
            // 从ttc加载的字体在保存(子集化)时仍需读取原文件,只能在save之后关闭
            for (Closeable r : resources) {
                try {
                    r.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private PDFont loadFont(PDDocument doc, List<Closeable> resources) {
        List<String> paths = new ArrayList<>();
        if (StrUtil.isNotBlank(fontPath)) {
            paths.add(fontPath.trim());
        }
        paths.addAll(FONT_CANDIDATES);
        for (String path : paths) {
            File file = new File(path);
            if (!file.isFile()) {
                continue;
            }
            try {
                if (path.toLowerCase(Locale.ROOT).endsWith(".ttc")) {
                    TrueTypeCollection ttc = new TrueTypeCollection(file);
                    resources.add(ttc);
                    TrueTypeFont[] first = new TrueTypeFont[1];
                    ttc.processAllFonts(ttf -> {
                        if (first[0] == null) {
                            first[0] = ttf;
                        }
                    });
                    if (first[0] != null) {
                        return PDType0Font.load(doc, first[0], true);
                    }
                } else {
                    return PDType0Font.load(doc, file);
                }
            } catch (IOException e) {
                log.warn("加载合同字体失败:{}", path, e);
            }
        }
        throw new GlobalException("服务器未找到可用的中文字体,请配置 rent.contract.font-path");
    }

    /**
     * 金额转人民币大写,如 3500 -> 叁仟伍佰元整
     */
    static String toChineseAmount(long amount) {
        if (amount <= 0) {
            return "零元整";
        }
        String[] digits = {"零", "壹", "贰", "叁", "肆", "伍", "陆", "柒", "捌", "玖"};
        String[] units = {"", "拾", "佰", "仟"};
        String[] sections = {"", "万", "亿", "万亿"};
        List<Integer> parts = new ArrayList<>();
        while (amount > 0) {
            parts.add((int)(amount % 10000));
            amount /= 10000;
        }
        StringBuilder result = new StringBuilder();
        boolean pendingZero = false;
        for (int idx = parts.size() - 1; idx >= 0; idx--) {
            int part = parts.get(idx);
            if (part == 0) {
                pendingZero = result.length() > 0;
                continue;
            }
            if (result.length() > 0 && (pendingZero || part < 1000)) {
                result.append("零");
            }
            pendingZero = false;
            StringBuilder sec = new StringBuilder();
            boolean zero = false;
            for (int i = 3; i >= 0; i--) {
                int digit = part / (int)Math.pow(10, i) % 10;
                if (digit == 0) {
                    zero = sec.length() > 0;
                } else {
                    if (zero) {
                        sec.append("零");
                        zero = false;
                    }
                    sec.append(digits[digit]).append(units[i]);
                }
            }
            result.append(sec).append(sections[idx]);
        }
        return result.append("元整").toString();
    }

    private static class Writer implements Closeable {

        private final PDDocument doc;
        private final PDFont font;
        private final Map<Integer, Boolean> glyphCache = new HashMap<>();
        private PDPageContentStream cs;
        private float y;
        private float width;

        Writer(PDDocument doc, PDFont font) throws IOException {
            this.doc = doc;
            this.font = font;
            newPage();
        }

        private void newPage() throws IOException {
            if (cs != null) {
                cs.close();
            }
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            cs = new PDPageContentStream(doc, page);
            y = page.getMediaBox().getHeight() - MARGIN;
            width = page.getMediaBox().getWidth() - 2 * MARGIN;
        }

        private void ensure(float height) throws IOException {
            if (y - height < MARGIN) {
                newPage();
            }
        }

        void gap(float h) {
            y -= h;
        }

        void centered(String text, float size) throws IOException {
            String safe = sanitize(text);
            float lh = size * LINE_HEIGHT_RATIO;
            ensure(lh);
            y -= lh;
            show(safe, MARGIN + (width - textWidth(safe, size)) / 2, y, size);
        }

        void heading(String text) throws IOException {
            gap(4);
            paragraph(text, HEADING_SIZE);
        }

        void paragraph(String text, float size) throws IOException {
            float lh = size * LINE_HEIGHT_RATIO;
            for (String raw : sanitize(text).split("\n")) {
                for (String line : wrap(raw, size)) {
                    ensure(lh);
                    y -= lh;
                    show(line, MARGIN, y, size);
                }
            }
        }

        void signatures(byte[] leftSign, byte[] rightSign, String leftName, String rightName, String date)
            throws IOException {
            float lh = TEXT_SIZE * LINE_HEIGHT_RATIO;
            ensure(lh * 3 + SIGN_MAX_HEIGHT + 8);
            float rightX = MARGIN + width / 2;
            y -= lh;
            show(sanitize("甲方(出租方)签字:"), MARGIN, y, TEXT_SIZE);
            show(sanitize("乙方(承租方)签字:"), rightX, y, TEXT_SIZE);
            float top = y - 6;
            drawFit(leftSign, MARGIN, top);
            drawFit(rightSign, rightX, top);
            y = top - SIGN_MAX_HEIGHT - 2;
            y -= lh;
            show(sanitize("姓名:" + leftName), MARGIN, y, TEXT_SIZE);
            show(sanitize("姓名:" + rightName), rightX, y, TEXT_SIZE);
            y -= lh;
            show(sanitize("签署日期:" + date), MARGIN, y, TEXT_SIZE);
            show(sanitize("签署日期:" + date), rightX, y, TEXT_SIZE);
        }

        private void drawFit(byte[] imageBytes, float x, float top) throws IOException {
            PDImageXObject image = PDImageXObject.createFromByteArray(doc, imageBytes, "sign");
            float scale = Math.min(SIGN_MAX_WIDTH / image.getWidth(), SIGN_MAX_HEIGHT / image.getHeight());
            float w = image.getWidth() * scale;
            float h = image.getHeight() * scale;
            cs.drawImage(image, x, top - h, w, h);
        }

        private void show(String text, float x, float baseline, float size) throws IOException {
            if (text.isEmpty()) {
                return;
            }
            cs.beginText();
            cs.setFont(font, size);
            cs.newLineAtOffset(x, baseline);
            cs.showText(text);
            cs.endText();
        }

        private List<String> wrap(String text, float size) throws IOException {
            List<String> lines = new ArrayList<>();
            StringBuilder line = new StringBuilder();
            float lineWidth = 0;
            int i = 0;
            while (i < text.length()) {
                int cp = text.codePointAt(i);
                String ch = new String(Character.toChars(cp));
                float w = textWidth(ch, size);
                if (lineWidth + w > width && line.length() > 0) {
                    lines.add(line.toString());
                    line.setLength(0);
                    lineWidth = 0;
                }
                line.append(ch);
                lineWidth += w;
                i += Character.charCount(cp);
            }
            lines.add(line.toString());
            return lines;
        }

        private float textWidth(String text, float size) throws IOException {
            return font.getStringWidth(text) / 1000 * size;
        }

        /**
         * 字体缺少的字符(生僻字、emoji)会导致 showText 抛异常,统一替换为问号
         */
        private String sanitize(String text) {
            if (text == null) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            text.codePoints().forEach(cp -> {
                if (cp == '\n') {
                    sb.append('\n');
                    return;
                }
                if (Character.isISOControl(cp)) {
                    sb.append(' ');
                    return;
                }
                boolean ok = glyphCache.computeIfAbsent(cp, k -> {
                    try {
                        font.encode(new String(Character.toChars(k)));
                        return true;
                    } catch (IllegalArgumentException | IOException e) {
                        return false;
                    }
                });
                sb.append(ok ? new String(Character.toChars(cp)) : "?");
            });
            return sb.toString();
        }

        @Override
        public void close() throws IOException {
            if (cs != null) {
                cs.close();
            }
        }
    }
}
