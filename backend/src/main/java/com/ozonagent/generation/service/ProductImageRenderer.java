package com.ozonagent.generation.service;

import com.ozonagent.generation.model.ImageCrop;
import com.ozonagent.generation.model.ImageLayout;
import com.ozonagent.generation.model.LayoutPoint;
import com.ozonagent.generation.model.MeasurementLine;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.PlanCopy;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.BasicStroke;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Rectangle;
import java.awt.geom.Line2D;
import java.awt.geom.Point2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 校验本地图片并把已经核实的俄语文案排到竖版套图上。 */
@Component
public class ProductImageRenderer {
    private static final int WIDTH = 900;
    private static final int HEIGHT = 1200;
    private static final long MAX_PIXELS = 24_000_000L;
    private static final Color PAPER = new Color(251, 242, 226);
    private static final Color WHITE = new Color(255, 252, 246);
    private static final Color INK = new Color(48, 27, 29);
    private static final Color BURGUNDY = new Color(93, 34, 42);
    private static final Color TERRACOTTA = new Color(171, 65, 51);
    private static final Color PEACH = new Color(239, 201, 173);
    private static final Pattern METRIC_CAPTION = Pattern.compile(
            "^([0-9]+(?:[.,][0-9]+)?(?:\\s*×\\s*[0-9]+(?:[.,][0-9]+)?){0,2})\\s+(мм|см|м)$");
    private static final Pattern SHORT_RUSSIAN_PREPOSITION = Pattern.compile(
            "(?iu)(?<![\\p{L}\\p{N}])(в|к|с|у|о|на|по|за|из|от|до|об) +(?=\\p{L})");

    /**
     * 检查文件头与像素数，并解码成 Java 可以排版的图像。
     *
     * @param content 来自本地素材或供应商的原始字节
     * @return 已解码的非空图像
     * @throws IOException 文件损坏、不可读或超出像素上限
     */
    public BufferedImage decode(byte[] content) throws IOException {
        try (ImageInputStream stream = ImageIO.createImageInputStream(new ByteArrayInputStream(content))) {
            if (stream == null) {
                throw new IOException("无法读取图片文件。");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) {
                throw new IOException("没有可识别的图片数据。");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS) {
                    throw new IOException("图片像素超出排版支持范围。");
                }
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }

    /**
     * 将计划文案与底图组合。按实际文字宽度换行和缩放，保留主体图像的比例。
     *
     * @param plan 当前已校验的单图计划
     * @param base 解码后的原图或供应商底图
     * @return 完整 PNG 成图
     * @throws IOException 字体缺少必要字形、文案无法放入版面或 PNG 写入失败
     */
    public byte[] render(ImagePlan plan, BufferedImage base) throws IOException {
        return render(plan, base, null);
    }

    /**
     * 使用已核对的版面数据排版，尺寸从计划文案取值，坐标只控制显示位置。
     *
     * @param plan 通过业务校验的单图计划
     * @param base 已解码的原图或生成底图
     * @param layout 可选的裁切区域和测量端点
     * @return 成图 PNG
     * @throws IOException 字体、输出格式或排版失败
     */
    public byte[] render(ImagePlan plan, BufferedImage base, ImageLayout layout) throws IOException {
        if (layout != null && layout.focus() != null && !"FUNCTION".equals(plan.type())) {
            throw new IllegalArgumentException("功能标注点须应用于功能图。");
        }
        Rectangle source = cropBounds(base, layout == null ? null : layout.crop());
        BufferedImage canvas = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = canvas.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            // 1. 恢复历史本地排版所用的图型模板。模型整图生成只调用本类的编解码方法。
            Rectangle target = switch (plan.type()) {
                case "DETAIL", "SELLING_POINT" -> drawDetail(graphics, plan, base, source);
                case "FUNCTION" -> drawFunction(graphics, plan, base, source, layout);
                case "DIMENSION" -> drawDimension(graphics, plan, base, source);
                case "SCENE" -> drawScene(graphics, plan, base, source);
                default -> drawCover(graphics, plan, base, source);
            };

            // 2. 将真实测量点映射到版面。几何坐标只决定文字和箭头的位置。
            if (layout != null && layout.measurements() != null && !layout.measurements().isEmpty()) {
                drawMeasurements(graphics, plan, base, source, target, layout.measurements());
            }
        } finally {
            graphics.dispose();
        }
        return png(canvas);
    }

    /**
     * 生成可被浏览器预览的 PNG 字节。
     *
     * @param image 已校验的图片
     * @return PNG 数据
     * @throws IOException PNG 无法编码
     */
    public byte[] png(BufferedImage image) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", output)) {
            throw new IOException("无法编码 PNG 图片。");
        }
        return output.toByteArray();
    }

    /**
     * 以整页商品摄影组织首图，让标题放在底图上方预留的空间内。
     *
     * @param graphics 当前画布
     * @param plan 通过校验的主图计划
     * @param base 已保存的商品照片
     * @param source 底图内要显示的区域
     * @return 摄影区的实际照片范围
     * @throws IOException 文案无法排入标题区
     */
    private Rectangle drawCover(Graphics2D graphics, ImagePlan plan, BufferedImage base, Rectangle source)
            throws IOException {
        graphics.setPaint(new GradientPaint(0, 0, WHITE, WIDTH, HEIGHT, PEACH));
        graphics.fillRect(0, 0, WIDTH, HEIGHT);
        Rectangle photo = drawProduct(graphics, base, source, new Rectangle(0, 0, WIDTH, HEIGHT));
        Color transparentPaper = new Color(PAPER.getRed(), PAPER.getGreen(), PAPER.getBlue(), 0);
        graphics.setPaint(new GradientPaint(0, 150, PAPER, 0, 330, transparentPaper));
        graphics.fillRect(0, 0, WIDTH, 330);
        graphics.setColor(BURGUNDY);
        graphics.fillRect(51, 50, 48, 6);
        drawCaptions(graphics, plan.copy(), new Rectangle(51, 70, 798, 184), 83, 33, INK, BURGUNDY);
        return photo;
    }

    /**
     * 让纹样和纹理占据画面主体，将已核对的局部置于大面积深色背景中。
     *
     * @param graphics 当前画布
     * @param plan 已校验的细节或卖点计划
     * @param base 素材原图
     * @param source 当前锁定的照片区域
     * @return 局部照片在画面中的像素位置
     * @throws IOException 文案无法排入顶部和底部的标题区
     */
    private Rectangle drawDetail(Graphics2D graphics, ImagePlan plan, BufferedImage base, Rectangle source)
            throws IOException {
        graphics.setPaint(new GradientPaint(0, 0, BURGUNDY, WIDTH, HEIGHT, INK));
        graphics.fillRect(0, 0, WIDTH, HEIGHT);
        graphics.setColor(PEACH);
        graphics.fillRect(52, 61, 46, 5);
        graphics.drawRect(72, 270, 775, 758);
        drawCaptions(graphics, plan.copy().subList(0, 1), new Rectangle(52, 90, 795, 158), 68, 30, WHITE, PEACH);
        if (plan.copy().size() > 1) {
            drawCaptions(graphics, plan.copy().subList(1, plan.copy().size()),
                    new Rectangle(72, 1050, 775, 114), 35, 30, PEACH, PEACH);
        }
        return drawProduct(graphics, base, source, new Rectangle(0, 248, 825, 760));
    }

    /**
     * 使用局部大图、实物小图和指示点解释功能。只有提供原图坐标时才画指示点。
     *
     * @param graphics 当前画布
     * @param plan 已核验的功能图计划
     * @param base 素材原图
     * @param source 要放大的照片范围
     * @param layout 可选的功能标注位置
     * @return 功能照片在画面中的像素位置
     * @throws IOException 文案无法排入标题区
     */
    private Rectangle drawFunction(Graphics2D graphics, ImagePlan plan, BufferedImage base, Rectangle source,
                                   ImageLayout layout) throws IOException {
        graphics.setColor(PAPER);
        graphics.fillRect(0, 0, WIDTH, HEIGHT);
        graphics.setColor(BURGUNDY);
        graphics.fillRect(0, 810, WIDTH, 390);
        graphics.setColor(TERRACOTTA);
        graphics.fillRect(52, 66, 39, 6);
        drawCaptions(graphics, plan.copy(), new Rectangle(52, 93, 796, 193), 67, 33, INK, BURGUNDY);
        Rectangle photo = drawProduct(graphics, base, source, new Rectangle(49, 301, 802, 795));
        if (layout != null && layout.focus() != null) {
            drawFocus(graphics, base, source, photo, layout.focus());
        }
        if (layout != null && layout.crop() != null) {
            Rectangle full = cropBounds(base, null);
            graphics.setColor(WHITE);
            graphics.fillRect(53, 892, 260, 260);
            Rectangle thumbnail = drawProduct(graphics, base, full, new Rectangle(63, 902, 240, 240));
            double scaleX = (double) thumbnail.width / full.width;
            double scaleY = (double) thumbnail.height / full.height;
            graphics.setColor(TERRACOTTA);
            graphics.setStroke(new BasicStroke(4));
            graphics.drawRect(thumbnail.x + (int) Math.round(source.x * scaleX),
                    thumbnail.y + (int) Math.round(source.y * scaleY),
                    (int) Math.round(source.width * scaleX), (int) Math.round(source.height * scaleY));
        }
        return photo;
    }

    /**
     * 标出功能点，并在对比度变化的照片上保留双层轮廓。
     *
     * @param graphics 当前画布
     * @param base 素材原图
     * @param source 选定的局部区域
     * @param photo 成图上的局部照片位置
     * @param focus 在原图上人工核对的功能位置
     */
    private void drawFocus(Graphics2D graphics, BufferedImage base, Rectangle source, Rectangle photo, LayoutPoint focus) {
        if (!validPoint(focus)) {
            throw new IllegalArgumentException("功能标注点须落在原图内。");
        }
        Point2D.Double point = canvasPoint(focus, base, source, photo);
        int x = (int) Math.round(point.x);
        int y = (int) Math.round(point.y);
        graphics.setColor(WHITE);
        graphics.setStroke(new BasicStroke(8));
        graphics.drawOval(x - 42, y - 42, 84, 84);
        graphics.setColor(TERRACOTTA);
        graphics.setStroke(new BasicStroke(3));
        graphics.drawOval(x - 42, y - 42, 84, 84);
    }

    /**
     * 把已经核实的数值作为尺寸图的视觉重点，为实物和测量线保留完整空间。
     *
     * @param graphics 当前画布
     * @param plan 尺寸图计划
     * @param base 素材原图
     * @param source 原图显示范围
     * @return 尺寸线需要使用的照片位置
     * @throws IOException 尺寸文字无法排入标题区
     */
    private Rectangle drawDimension(Graphics2D graphics, ImagePlan plan, BufferedImage base, Rectangle source)
            throws IOException {
        graphics.setColor(PAPER);
        graphics.fillRect(0, 0, WIDTH, HEIGHT);
        graphics.setColor(BURGUNDY);
        graphics.fillRect(0, 0, WIDTH, 296);
        graphics.setColor(PEACH);
        graphics.fillRect(57, 64, 43, 5);
        drawCaptions(graphics, plan.copy(), new Rectangle(57, 83, 786, 185), 105, 33, WHITE, PEACH);
        graphics.setColor(WHITE);
        graphics.fillRoundRect(40, 342, 820, 795, 26, 26);
        return drawProduct(graphics, base, source, new Rectangle(85, 360, 730, 758));
    }

    /**
     * 让使用环境成为画面主体，把俄语场景文案放在下方独立区域。
     *
     * @param graphics 当前画布
     * @param plan 场景图计划
     * @param base 已保存的场景底图
     * @param source 底图内要显示的区域
     * @return 场景照片在画面中的像素位置
     * @throws IOException 场景文案超出底部区域
     */
    private Rectangle drawScene(Graphics2D graphics, ImagePlan plan, BufferedImage base, Rectangle source)
            throws IOException {
        graphics.setColor(PAPER);
        graphics.fillRect(0, 0, WIDTH, HEIGHT);
        Rectangle photo = drawProduct(graphics, base, source, new Rectangle(0, 0, WIDTH, HEIGHT));
        Color transparentInk = new Color(INK.getRed(), INK.getGreen(), INK.getBlue(), 0);
        graphics.setPaint(new GradientPaint(0, 887, transparentInk, 0, 1115, INK));
        graphics.fillRect(0, 887, WIDTH, 313);
        graphics.setColor(PEACH);
        graphics.fillRect(52, 1008, 43, 5);
        drawCaptions(graphics, plan.copy(), new Rectangle(52, 1023, 796, 150), 74, 32, WHITE, PEACH);
        return photo;
    }

    /**
     * 先为整组文案计算可容纳的字体和行数，再绘制，避免后一条文字超出文字区。
     *
     * @param graphics 当前画布
     * @param captions 已校验的俄语文案
     * @param area 允许排字的像素范围
     * @param titleSize 首条文案的目标字号
     * @param secondarySize 后续文案的目标字号
     * @param titleColor 首条文案的颜色
     * @param secondaryColor 后续文案的颜色
     * @throws IOException 缺少俄语字形或最小字号仍放不下
     */
    private void drawCaptions(Graphics2D graphics, List<PlanCopy> captions, Rectangle area, int titleSize,
                              int secondarySize, Color titleColor, Color secondaryColor) throws IOException {
        for (int reduction = 0; reduction <= titleSize - 22; reduction += 2) {
            List<List<String>> groups = new ArrayList<>();
            List<Font> fonts = new ArrayList<>();
            int blockHeight = 0;
            for (int index = 0; index < captions.size(); index++) {
                boolean title = index == 0;
                int size = Math.max(22, (title ? titleSize : secondarySize) - reduction);
                Font font = new Font(Font.SANS_SERIF, title ? Font.BOLD : Font.PLAIN, size);
                String text = captions.get(index).text();
                if (font.canDisplayUpTo(text) >= 0) {
                    throw new IOException("运行字体缺少当前俄语文案的字形。");
                }
                FontMetrics metrics = graphics.getFontMetrics(font);
                List<String> lines = wrap(text, metrics, area.width);
                if (lines.isEmpty()) {
                    break;
                }
                fonts.add(font);
                groups.add(lines);
                blockHeight += metrics.getHeight() * lines.size();
                if (index > 0) {
                    blockHeight += 10;
                }
            }
            if (groups.size() != captions.size() || blockHeight > area.height) {
                continue;
            }
            int top = area.y;
            for (int index = 0; index < groups.size(); index++) {
                graphics.setFont(fonts.get(index));
                graphics.setColor(index == 0 ? titleColor : secondaryColor);
                FontMetrics metrics = graphics.getFontMetrics();
                for (String line : groups.get(index)) {
                    graphics.drawString(line, area.x, top + metrics.getAscent());
                    top += metrics.getHeight();
                }
                top += 10;
            }
            return;
        }
        throw new IOException("俄语文案超出了可用排版范围。");
    }

    /**
     * 用实测字宽进行按词换行。
     *
     * @param text 待排版文案
     * @param metrics 当前字体的字宽
     * @param width 每行最大像素宽度
     * @return 布局行，无可用单行时为空列表
     */
    private List<String> wrap(String text, FontMetrics metrics, int width) {
        List<String> lines = new ArrayList<>();
        String line = "";
        String normalized = SHORT_RUSSIAN_PREPOSITION.matcher(text.strip()).replaceAll("$1\u00A0");
        for (String word : normalized.split("\\s+")) {
            if (metrics.stringWidth(word) > width) {
                return List.of();
            }
            String candidate = line.isEmpty() ? word : line + " " + word;
            if (metrics.stringWidth(candidate) > width) {
                lines.add(line);
                line = word;
            } else {
                line = candidate;
            }
        }
        lines.add(line);
        return lines;
    }

    /**
     * 将选定的照片区域等比放进画布，返回实际绘制位置供测量线变换使用。
     *
     * @param graphics 当前画布
     * @param base 商品底图
     * @param source 原图内用于排版的区域
     * @param area 版面允许放置照片的区域
     * @return 实际显示的图片像素范围
     */
    private Rectangle drawProduct(Graphics2D graphics, BufferedImage base, Rectangle source, Rectangle area) {
        double scale = Math.min((double) area.width / source.width, (double) area.height / source.height);
        int width = Math.max(1, (int) Math.round(scale * source.width));
        int height = Math.max(1, (int) Math.round(scale * source.height));
        Rectangle target = new Rectangle(area.x + (area.width - width) / 2, area.y + (area.height - height) / 2,
                width, height);
        graphics.drawImage(base, target.x, target.y, target.x + width, target.y + height,
                source.x, source.y, source.x + source.width, source.y + source.height, null);
        return target;
    }

    /**
     * 将可选裁切范围转成原图像素坐标，越界和空框由调用方提示修改。
     *
     * @param image 已解码的原图
     * @param crop 工作台提交的归一化裁切范围
     * @return 原图内有效的矩形区域
     */
    private Rectangle cropBounds(BufferedImage image, ImageCrop crop) {
        int width = image.getWidth();
        int height = image.getHeight();
        if (crop == null) {
            return new Rectangle(0, 0, width, height);
        }
        LayoutPoint first = crop.topLeft();
        LayoutPoint last = crop.bottomRight();
        if (!validPoint(first) || !validPoint(last) || first.x() >= last.x() || first.y() >= last.y()) {
            throw new IllegalArgumentException("裁切范围须使用原图内的有效左上角和右下角。");
        }
        int left = (int) Math.floor(first.x() * width);
        int top = (int) Math.floor(first.y() * height);
        int right = (int) Math.ceil(last.x() * width);
        int bottom = (int) Math.ceil(last.y() * height);
        return new Rectangle(left, top, right - left, bottom - top);
    }

    /**
     * 判断点位是否落在源图边界内，同时排除非法的浮点值。
     *
     * @param point 原图上的归一化点位
     * @return x 和 y 均在 0 到 1 之间时为 true
     */
    private boolean validPoint(LayoutPoint point) {
        return point != null && point.x() >= 0 && point.x() <= 1 && point.y() >= 0 && point.y() <= 1;
    }

    /**
     * 按确认的端点绘制尺寸线，同一文案中的同一个测量轴只使用一次。
     *
     * @param graphics 当前画布
     * @param plan 包含已核实尺寸的单图计划
     * @param original 原图实际像素
     * @param source 原图显示范围
     * @param target 画布上的图像位置
     * @param marks 布局指定的测量线
     */
    private void drawMeasurements(Graphics2D graphics, ImagePlan plan, BufferedImage original, Rectangle source,
                                  Rectangle target, List<MeasurementLine> marks) {
        if (!"DIMENSION".equals(plan.type())) {
            throw new IllegalArgumentException("测量线须应用于尺寸图计划。");
        }
        Set<String> usedAxes = new HashSet<>();
        for (MeasurementLine mark : marks) {
            if (mark == null || !validPoint(mark.start()) || !validPoint(mark.end()) || !Double.isFinite(mark.offset())
                    || Math.abs(mark.offset()) > 0.25) {
                throw new IllegalArgumentException("尺寸线的端点或偏移超出范围。");
            }
            String label = measurementLabel(plan, mark);
            if (!usedAxes.add(mark.captionIndex() + "-" + mark.axisIndex())) {
                throw new IllegalArgumentException("同一测量轴只能标注一次。");
            }
            Point2D.Double first = canvasPoint(mark.start(), original, source, target);
            Point2D.Double second = canvasPoint(mark.end(), original, source, target);
            double offset = mark.offset() * Math.min(target.width, target.height);
            drawMeasurement(graphics, first, second, offset, label);
        }
    }

    /**
     * 从经过校验的俄语尺寸文案提取该轴的原数值和单位。
     *
     * @param plan 包含原始尺寸文案的单图计划
     * @param mark 指定文案和测量轴的下标
     * @return 单条测量线使用的俄语标注
     */
    private String measurementLabel(ImagePlan plan, MeasurementLine mark) {
        Integer captionIndex = mark.captionIndex();
        Integer axisIndex = mark.axisIndex();
        if (captionIndex == null || axisIndex == null || captionIndex < 0 || captionIndex >= plan.copy().size()) {
            throw new IllegalArgumentException("尺寸线须引用计划中的已核实尺寸文案。");
        }
        Matcher match = METRIC_CAPTION.matcher(plan.copy().get(captionIndex).text());
        if (match.matches()) {
            String[] axes = match.group(1).split("\\s*×\\s*");
            if (axisIndex >= 0 && axisIndex < axes.length) {
                return axes[axisIndex] + " " + match.group(2);
            }
        }
        throw new IllegalArgumentException("测量轴和计划文案的数值或单位无法对应。");
    }

    /**
     * 在裁切及缩放之后恢复源图点位在最终画布上的位置。
     *
     * @param point 源图归一化坐标
     * @param original 源图像素
     * @param source 裁切区域
     * @param target 画布上的图片位置
     * @return 在最终 PNG 上的点位
     */
    private Point2D.Double canvasPoint(LayoutPoint point, BufferedImage original, Rectangle source, Rectangle target) {
        double x = (point.x() * original.getWidth() - source.x) / source.width;
        double y = (point.y() * original.getHeight() - source.y) / source.height;
        if (!validPoint(new LayoutPoint(x, y))) {
            throw new IllegalArgumentException("标注点须保留在裁切区域内。");
        }
        return new Point2D.Double(target.x + x * target.width, target.y + y * target.height);
    }

    /**
     * 将双向箭头画在测量对象侧边，保留从箭头到两个原始端点的引线。
     *
     * @param graphics 当前画布
     * @param first 原图对象的测量起点
     * @param second 原图对象的测量终点
     * @param offset 沿两点连线的法线方向偏移的像素值
     * @param label 从计划取回的单轴尺寸和单位
     */
    private void drawMeasurement(Graphics2D graphics, Point2D.Double first, Point2D.Double second, double offset, String label) {
        double dx = second.x - first.x;
        double dy = second.y - first.y;
        double length = Math.hypot(dx, dy);
        if (length < 34) {
            throw new IllegalArgumentException("两个测量端点过近，请重新选取。");
        }
        double alongX = dx / length;
        double alongY = dy / length;
        double normalX = -alongY;
        double normalY = alongX;
        Point2D.Double start = new Point2D.Double(first.x + offset * normalX, first.y + offset * normalY);
        Point2D.Double end = new Point2D.Double(second.x + offset * normalX, second.y + offset * normalY);
        double labelGap = Math.copySign(26, offset);
        double labelX = (start.x + end.x) / 2 + labelGap * normalX;
        double labelY = (start.y + end.y) / 2 + labelGap * normalY;
        graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 25));
        FontMetrics metrics = graphics.getFontMetrics();
        int labelWidth = metrics.stringWidth(label) + 24;
        int labelHeight = metrics.getHeight() + 10;
        Rectangle bounds = new Rectangle((int) Math.round(labelX - labelWidth / 2.0),
                (int) Math.round(labelY - labelHeight / 2.0), labelWidth, labelHeight);
        Rectangle safeArea = new Rectangle(5, 5, WIDTH - 10, HEIGHT - 10);
        if (!safeArea.contains(start) || !safeArea.contains(end) || !safeArea.contains(bounds)) {
            throw new IllegalArgumentException("尺寸线或文字将超出成图范围，请调整偏移。");
        }

        List<Line2D> strokes = new ArrayList<>(List.of(new Line2D.Double(first, start), new Line2D.Double(second, end),
                new Line2D.Double(start, end)));
        addArrow(strokes, start, alongX, alongY, normalX, normalY);
        addArrow(strokes, end, -alongX, -alongY, normalX, normalY);
        graphics.setColor(Color.WHITE);
        graphics.setStroke(new BasicStroke(6, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        strokes.forEach(graphics::draw);
        graphics.setColor(INK);
        graphics.setStroke(new BasicStroke(2.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        strokes.forEach(graphics::draw);
        graphics.setColor(PAPER);
        graphics.fillRoundRect(bounds.x, bounds.y, bounds.width, bounds.height, 12, 12);
        graphics.setColor(INK);
        graphics.drawString(label, bounds.x + 12, bounds.y + 5 + metrics.getAscent());
    }

    /**
     * 按测量线方向画出箭头的两翼。
     *
     * @param lines 待绘制的线段列表
     * @param tip 箭头所指的位置
     * @param alongX 箭头长度方向的 x 分量
     * @param alongY 箭头长度方向的 y 分量
     * @param normalX 箭头两翼方向的 x 分量
     * @param normalY 箭头两翼方向的 y 分量
     */
    private void addArrow(List<Line2D> lines, Point2D.Double tip, double alongX, double alongY, double normalX, double normalY) {
        double x = tip.x + 15 * alongX;
        double y = tip.y + 15 * alongY;
        lines.add(new Line2D.Double(tip.x, tip.y, x + 6 * normalX, y + 6 * normalY));
        lines.add(new Line2D.Double(tip.x, tip.y, x - 6 * normalX, y - 6 * normalY));
    }
}
