package com.example.schematic;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

final class PageClassifier {
    private static final Set<String> NON_SCHEMATIC_TITLES = Set.of(
            "title page", "cover page", "change notification", "table of contents",
            "structure identifier overview", "electrical cabinet", "cabinet layout",
            "terminal diagram", "terminal list", "device list", "device purchase list",
            "cable list", "cable purchase list", "parts list", "bill of materials",
            "klemmenlijst");
    record Result(String kind, String description, boolean noIntersections) {
        Result(String kind, String description) {
            this(kind, description, false);
        }
    }
    private record Line(int position, int start, int end) {
        int length() { return end - start + 1; }
    }
    private record DiagonalCrossing(boolean vertical, Line conductor, int position, int direction) {}
    private record Geometry(int width, int height, List<Line> horizontal, List<Line> vertical,
                            List<Line> dottedHorizontal, List<DiagonalCrossing> diagonalCrossings) {}
    private record Signature(boolean horizontal, int position, int start, int end) {}
    private record Grid(int rows, int columns, Set<Long> crossings, Set<Integer> rowPositions, double area,
                        int left, int right, int top, int bottom) {}

    private PageClassifier() {}

    // Overrides geometry-based classifications to non_diagram for known non-schematic titles or pages with no intersections and no schematic tags/signals.
    static List<Result> refineTitles(List<Result> results, List<String> titles, List<Boolean> hasSchematicIdentifiers) {
        if (results.size() != titles.size() || results.size() != hasSchematicIdentifiers.size()) {
            throw new IllegalArgumentException("Page classifications, titles and identifier flags must have the same size.");
        }
        List<String> cleaned = titles.stream()
                .map(title -> title.replaceFirst("\\s+\\+\\s*(?:[a-z]{1,8}\\d{1,8})?\\s*$", "").trim())
                .toList();
        Map<List<String>, Integer> suffixCounts = new HashMap<>();
        for (String title : cleaned) {
            if (title.isEmpty()) continue;
            List<String> words = List.of(title.split("\\s+"));
            for (int length = 2; length <= Math.min(8, words.size() - 1); length++) {
                suffixCounts.merge(List.copyOf(words.subList(words.size() - length, words.size())), 1, Integer::sum);
            }
        }
        int nonEmpty = (int) cleaned.stream().filter(title -> !title.isEmpty()).count();
        int threshold = Math.max(3, (int) Math.ceil(nonEmpty * 0.5));
        List<String> commonSuffix = suffixCounts.entrySet().stream()
                .filter(entry -> entry.getValue() >= threshold)
                .max(Comparator.<Map.Entry<List<String>, Integer>>comparingInt(Map.Entry::getValue)
                        .thenComparingInt(entry -> entry.getKey().size())
                        .thenComparing(entry -> String.join(" ", entry.getKey())))
                .map(Map.Entry::getKey)
                .orElse(List.of());
        List<Result> refined = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            String title = cleaned.get(i);
            String suffix = String.join(" ", commonSuffix);
            if (!suffix.isEmpty() && title.endsWith(" " + suffix)) {
                title = title.substring(0, title.length() - suffix.length()).trim();
            }
            if (isNonSchematicTitle(title)) {
                refined.add(new Result("non_diagram", "Page title identifies a non-schematic document type: " + title + "."));
            } else if (results.get(i).noIntersections() && !hasSchematicIdentifiers.get(i)) {
                refined.add(new Result("non_diagram", "Page has no intersecting line structure or device tags.", true));
            } else {
                refined.add(results.get(i));
            }
        }
        return refined;
    }

    private static boolean isNonSchematicTitle(String title) {
        if (title.isEmpty()) {
            return false;
        }
        if (NON_SCHEMATIC_TITLES.contains(title)) {
            return true;
        }
        for (String nonSchematic : NON_SCHEMATIC_TITLES) {
            if (title.startsWith(nonSchematic + " ")) {
                return true;
            }
        }
        return title.equals("klem-pl.") || title.endsWith(" klem-pl.")
                || title.equals("klemmenplan") || title.endsWith(" klemmenplan");
    }

    // Extracts line geometry across all PDF pages, tracks repeated margin lines, and classifies every page.
    static List<Result> classify(PDDocument document) throws IOException {
        PDFRenderer renderer = new PDFRenderer(document);
        List<Geometry> pages = new ArrayList<>();
        for (int i = 0; i < document.getNumberOfPages(); i++) {
            pages.add(extract(document, renderer, i));
        }
        Map<Signature, Integer> counts = new HashMap<>();
        for (Geometry page : pages) {
            Set<Signature> present = new HashSet<>();
            for (Line line : page.horizontal()) {
                if (inMargin(line, true, page)) present.add(signature(line, true, page));
            }
            for (Line line : page.vertical()) {
                if (inMargin(line, false, page)) present.add(signature(line, false, page));
            }
            for (Line line : page.dottedHorizontal()) {
                if (inMargin(line, true, page)) present.add(signature(line, true, page));
            }
            for (Signature signature : present) counts.merge(signature, 1, Integer::sum);
        }
        int threshold = Math.max(3, (int) Math.ceil(pages.size() * 0.25));
        return pages.stream().map(page -> classify(page, counts, threshold)).toList();
    }

    // Renders a single PDF page at up to 100 DPI (capped at 1600 px) and extracts its line geometry.
    private static Geometry extract(PDDocument document, PDFRenderer renderer, int pageIndex) throws IOException {
        PDRectangle box = document.getPage(pageIndex).getCropBox();
        float longest = Math.max(box.getWidth(), box.getHeight());
        if (!Float.isFinite(longest) || longest <= 0) {
            throw new IOException("PDF page " + (pageIndex + 1) + " has invalid dimensions.");
        }
        float dpi = Math.min(100f, 1600f * 72f / longest);
        BufferedImage image = renderer.renderImageWithDPI(pageIndex, dpi, ImageType.RGB);
        try {
            return extract(image);
        } finally {
            image.flush();
        }
    }

    // Classifies a standalone rendered image without cross-page repeated-margin filtering.
    static Result classify(BufferedImage image) {
        return classify(extract(image), Map.of(), Integer.MAX_VALUE);
    }

    // Thresholds image pixels by luminance into a dark-pixel mask and extracts solid and dotted line segments.
    private static Geometry extract(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        boolean[][] dark = new boolean[height][width];
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            image.getRGB(0, y, width, 1, row, 0, width);
            for (int x = 0; x < width; x++) {
                int rgb = row[x];
                int red = (rgb >> 16) & 255;
                int green = (rgb >> 8) & 255;
                int blue = rgb & 255;
                dark[y][x] = (red * 299 + green * 587 + blue * 114) < 190000;
            }
        }
        List<Line> horizontal = lines(dark, true, 1);
        List<Line> vertical = lines(dark, false, 1);
        List<Line> dottedHorizontal = lines(dark, true, Math.max(3, (width + 199) / 200));
        List<DiagonalCrossing> diagonalCrossings = new ArrayList<>();
        findDiagonalCrossings(dark, vertical, true, diagonalCrossings);
        findDiagonalCrossings(dark, horizontal, false, diagonalCrossings);
        return new Geometry(width, height, horizontal, vertical, dottedHorizontal, diagonalCrossings);
    }

    // Checks whether a line lies within the outer 15% border margin of the page.
    private static boolean inMargin(Line line, boolean horizontal, Geometry page) {
        double x = horizontal ? (line.start() + line.end()) / 2.0 / page.width()
                : (double) line.position() / page.width();
        double y = horizontal ? (double) line.position() / page.height()
                : (line.start() + line.end()) / 2.0 / page.height();
        return x < 0.15 || x > 0.85 || y < 0.15 || y > 0.85;
    }

    // Normalizes a line's coordinates onto a 0-200 grid so repeated margin/title-block lines match across pages.
    private static Signature signature(Line line, boolean horizontal, Geometry page) {
        int outer = horizontal ? page.height() : page.width();
        int inner = horizontal ? page.width() : page.height();
        return new Signature(horizontal, Math.round(200f * line.position() / outer),
                Math.round(200f * line.start() / inner), Math.round(200f * line.end() / inner));
    }

    // Filters repeated margin lines, analyzes intersections and grids, and classifies a page as diagram, non_diagram, or uncertain.
    private static Result classify(Geometry page, Map<Signature, Integer> counts, int threshold) {
        List<Line> horizontal = page.horizontal().stream()
                .filter(line -> !inMargin(line, true, page)
                        || counts.getOrDefault(signature(line, true, page), 0) < threshold).toList();
        List<Line> vertical = page.vertical().stream()
                .filter(line -> !inMargin(line, false, page)
                        || counts.getOrDefault(signature(line, false, page), 0) < threshold).toList();
        if (horizontal.size() > 250 || vertical.size() > 250) {
            return new Result("uncertain", "Page is too geometrically complex for automatic classification; review required.");
        }
        int crossings = 0;
        int horizontalConnected = 0;
        int verticalConnected = 0;
        boolean[] verticalHasCrossing = new boolean[vertical.size()];
        for (Line h : horizontal) {
            boolean connected = false;
            for (int i = 0; i < vertical.size(); i++) {
                Line v = vertical.get(i);
                if (intersects(h, v)) {
                    crossings++;
                    connected = true;
                    verticalHasCrossing[i] = true;
                }
            }
            if (connected) horizontalConnected++;
        }
        for (boolean connected : verticalHasCrossing) {
            if (connected) verticalConnected++;
        }
        Grid grid = largestGrid(horizontal, vertical, page.width(), page.height());
        if (grid == null) {
            return new Result("uncertain", "Page grid is too complex for automatic classification; review required.");
        }
        if (!isTable(grid, crossings)) {
            List<Line> dotted = page.dottedHorizontal().stream()
                    .filter(line -> !inMargin(line, true, page)
                            || counts.getOrDefault(signature(line, true, page), 0) < threshold).toList();
            if (dotted.size() <= 250) {
                Grid dottedGrid = largestGrid(dotted, vertical, page.width(), page.height());
                if (dottedGrid != null) {
                    int dottedCrossings = 0;
                    for (Line h : dotted) {
                        for (Line v : vertical) {
                            if (intersects(h, v)) dottedCrossings++;
                        }
                    }
                    if (isTable(dottedGrid, dottedCrossings)) {
                        horizontal = dotted;
                        grid = dottedGrid;
                        crossings = dottedCrossings;
                    }
                }
            }
        }
        String evidence = String.format(Locale.ROOT,
                "Page geometry: %d horizontal and %d vertical line segments, %d orthogonal intersections, grid %dx%d.",
                horizontal.size(), vertical.size(), crossings, grid.rows(), grid.columns());
        if (isTable(grid, crossings)) {
            int outsideCrossings = 0;
            int outsideRows = 0;
            Set<Integer> outsideColumns = new HashSet<>();
            for (Line h : horizontal) {
                boolean outside = false;
                for (Line v : vertical) {
                    boolean outsideGrid = v.position() < grid.left() - 3 || v.position() > grid.right() + 3
                            || h.position() < grid.top() - 3 || h.position() > grid.bottom() + 3;
                    if (outsideGrid && !grid.rowPositions().contains(h.position())
                            && intersects(h, v) && !grid.crossings().contains(crossingKey(h, v))) {
                        outsideCrossings++;
                        outside = true;
                        outsideColumns.add(v.position());
                    }
                }
                if (outside) outsideRows++;
            }
            int outsideThreshold = Math.max(6, (int) Math.ceil(crossings * 0.15));
            if (outsideCrossings >= outsideThreshold && outsideRows >= 3 && outsideColumns.size() >= 3) {
                return new Result("uncertain", "Table-like grid with other intersecting lines; manual review required. " + evidence);
            }
            return new Result("non_diagram", "Regular table-like grid. " + evidence);
        }
        if (crossings >= 6 && horizontalConnected >= 3 && verticalConnected >= 3
                && grid.rows() < 5) {
            return new Result("diagram", "Intersecting, non-grid line structure. " + evidence);
        }
        if (hasSparseConductors(horizontal, vertical, page.width(), page.height())) {
            return new Result("diagram", "Parallel conductors connected by a localized line structure. " + evidence);
        }
        if ((horizontal.size() != page.horizontal().size() || vertical.size() != page.vertical().size())
                && page.horizontal().size() <= 250 && page.vertical().size() <= 250
                && hasSparseConductors(page.horizontal(), page.vertical(), page.width(), page.height())) {
            Grid originalGrid = largestGrid(page.horizontal(), page.vertical(), page.width(), page.height());
            int originalCrossings = 0;
            for (Line h : page.horizontal()) {
                for (Line v : page.vertical()) {
                    if (intersects(h, v)) originalCrossings++;
                }
            }
            if (originalGrid != null && !isTable(originalGrid, originalCrossings)) {
                return new Result("diagram", "Parallel conductors connected by a localized line structure, "
                        + "including repeated margin geometry. " + String.format(Locale.ROOT,
                        "Unfiltered page geometry: %d horizontal and %d vertical line segments, %d intersections, grid %dx%d.",
                        page.horizontal().size(), page.vertical().size(), originalCrossings,
                        originalGrid.rows(), originalGrid.columns()));
            }
        }
        int diagonalCrossings = alignedDiagonalCrossings(page, horizontal, vertical);
        if (diagonalCrossings >= 3) {
            return new Result("diagram", "Parallel conductors with " + diagonalCrossings
                    + " aligned diagonal crossings. " + evidence);
        }
        if (crossings == 0 && (horizontal.isEmpty() || vertical.isEmpty())
                && Math.max(horizontal.size(), vertical.size()) <= 6) {
            return new Result("non_diagram", "No intersecting line structure. " + evidence, true);
        }
        return new Result("uncertain", "Page structure is sparse or ambiguous; manual review required. " + evidence,
                crossings == 0);
    }

    private static void findDiagonalCrossings(boolean[][] dark, List<Line> conductors, boolean vertical,
                                               List<DiagonalCrossing> crossings) {
        int acrossLimit = vertical ? dark[0].length : dark.length;
        int alongLimit = vertical ? dark.length : dark[0].length;
        for (Line conductor : conductors) {
            int across = conductor.position();
            if (conductor.length() < Math.max(20, alongLimit / 10) || across < 4 || across >= acrossLimit - 4) {
                continue;
            }
            int lastPositive = -10;
            int lastNegative = -10;
            for (int along = Math.max(5, conductor.start() + 5);
                 along <= Math.min(alongLimit - 6, conductor.end() - 5); along++) {
                if (!pixel(dark, vertical, across, along)) continue;
                for (int direction = -1; direction <= 1; direction += 2) {
                    if (along - (direction < 0 ? lastNegative : lastPositive) <= 3) continue;
                    int left = 0;
                    int right = 0;
                    for (int offset = 2; offset <= 4; offset++) {
                        if (nearPixel(dark, vertical, across - offset, along - direction * offset)) left++;
                        if (nearPixel(dark, vertical, across + offset, along + direction * offset)) right++;
                    }
                    if (left >= 2 && right >= 2) {
                        crossings.add(new DiagonalCrossing(vertical, conductor, along, direction));
                        if (direction < 0) lastNegative = along;
                        else lastPositive = along;
                    }
                }
            }
        }
    }

    private static boolean nearPixel(boolean[][] dark, boolean vertical, int across, int along) {
        return pixel(dark, vertical, across, along - 1) || pixel(dark, vertical, across, along)
                || pixel(dark, vertical, across, along + 1);
    }

    private static boolean pixel(boolean[][] dark, boolean vertical, int across, int along) {
        return vertical ? dark[along][across] : dark[across][along];
    }

    private static int alignedDiagonalCrossings(Geometry page, List<Line> horizontal, List<Line> vertical) {
        Set<Line> horizontalSet = new HashSet<>(horizontal);
        Set<Line> verticalSet = new HashSet<>(vertical);
        List<DiagonalCrossing> crossings = page.diagonalCrossings().stream()
                .filter(crossing -> (crossing.vertical() ? verticalSet : horizontalSet).contains(crossing.conductor()))
                .sorted(Comparator.comparing(DiagonalCrossing::vertical)
                        .thenComparingInt(DiagonalCrossing::direction)
                        .thenComparingInt(DiagonalCrossing::position))
                .toList();
        int best = 0;
        int groupStart = 0;
        while (groupStart < crossings.size()) {
            DiagonalCrossing first = crossings.get(groupStart);
            int groupEnd = groupStart + 1;
            while (groupEnd < crossings.size() && crossings.get(groupEnd).vertical() == first.vertical()
                    && crossings.get(groupEnd).direction() == first.direction()) {
                groupEnd++;
            }
            int tolerance = Math.max(3, (first.vertical() ? page.height() : page.width()) / 300);
            int acrossLimit = first.vertical() ? page.width() : page.height();
            TreeMap<Integer, Integer> positions = new TreeMap<>();
            int low = groupStart;
            int high = groupStart;
            for (int i = groupStart; i < groupEnd; i++) {
                int position = crossings.get(i).position();
                while (high < groupEnd && crossings.get(high).position() <= position + tolerance) {
                    positions.merge(crossings.get(high++).conductor().position(), 1, Integer::sum);
                }
                while (crossings.get(low).position() < position - tolerance) {
                    int conductor = crossings.get(low++).conductor().position();
                    positions.compute(conductor, (key, count) -> count == 1 ? null : count - 1);
                }
                if (positions.size() >= 3 && positions.lastKey() - positions.firstKey() >= acrossLimit * 0.015) {
                    best = Math.max(best, positions.size());
                }
            }
            groupStart = groupEnd;
        }
        return best;
    }

    private static boolean hasSparseConductors(List<Line> horizontal, List<Line> vertical, int width, int height) {
        int gap = Math.max(3, width / 25);
        int minLead = Math.max(12, width * 15 / 100);
        for (Line connector : vertical) {
            if (connector.position() < width * 0.15 || connector.position() > width * 0.85
                    || connector.length() > height * 0.25) {
                continue;
            }
            List<Line> rows = new ArrayList<>();
            for (Line h : horizontal) {
                if (!intersects(h, connector)) continue;
                boolean left = false;
                boolean right = false;
                for (Line lead : horizontal) {
                    if (Math.abs(lead.position() - h.position()) > 3) continue;
                    if (lead.start() <= connector.position() - minLead
                            && lead.end() >= connector.position() - gap) left = true;
                    if (lead.end() >= connector.position() + minLead
                            && lead.start() <= connector.position() + gap) right = true;
                }
                if (left && right && rows.stream().noneMatch(row -> Math.abs(row.position() - h.position()) <= 3)) {
                    rows.add(h);
                }
            }
            if (rows.size() < 3) continue;
            boolean bounded = vertical.stream().anyMatch(other ->
                    Math.abs(other.position() - connector.position()) >= width * 0.1
                            && rows.stream().filter(row -> horizontal.stream().anyMatch(lead ->
                                    Math.abs(lead.position() - row.position()) <= 3
                                            && intersects(lead, other))).count() >= 3);
            if (!bounded) return true;
        }
        return false;
    }

    // Checks whether a detected grid has enough rows, columns, page area, and share of intersections to be a table.
    private static boolean isTable(Grid grid, int crossings) {
        return grid.rows() >= 5 && grid.columns() >= 3 && grid.area() >= 0.15
                && grid.crossings().size() >= crossings * 0.7;
    }

    // Scans dark pixels along rows or columns to detect straight line segments and merges adjacent overlapping runs.
    private static List<Line> lines(boolean[][] dark, boolean horizontal, int allowedGap) {
        int outer = horizontal ? dark.length : dark[0].length;
        int inner = horizontal ? dark[0].length : dark.length;
        int minimumLength = Math.max(12, inner / 40);
        List<Line> found = new ArrayList<>();
        for (int position = 1; position < outer - 1; position++) {
            int start = -1;
            int lastDark = -1;
            int darkPixels = 0;
            for (int offset = 0; offset <= inner; offset++) {
                boolean pixel = offset < inner && (horizontal ? dark[position][offset] : dark[offset][position]);
                if (pixel) {
                    if (start < 0) start = offset;
                    lastDark = offset;
                    darkPixels++;
                } else if (start >= 0 && (offset == inner || offset - lastDark > allowedGap)) {
                    int length = lastDark - start + 1;
                    boolean border = length >= inner * 0.85
                            && (position < outer * 0.05 || position > outer * 0.95);
                    if (length >= minimumLength && darkPixels * (allowedGap > 1 ? 10 : 3) >= length && !border) {
                        found.add(new Line(position, start, lastDark));
                    }
                    start = -1;
                    darkPixels = 0;
                }
            }
        }
        List<Line> merged = new ArrayList<>();
        List<Line> active = new ArrayList<>();
        for (Line line : found) {
            for (Iterator<Line> iterator = active.iterator(); iterator.hasNext();) {
                Line previous = iterator.next();
                if (line.position() - previous.position() > 2) {
                    merged.add(previous);
                    iterator.remove();
                }
            }
            int match = -1;
            for (int i = active.size() - 1; i >= 0; i--) {
                Line previous = active.get(i);
                int overlap = Math.min(line.end(), previous.end()) - Math.max(line.start(), previous.start()) + 1;
                if (overlap >= Math.min(line.length(), previous.length()) * 0.8) {
                    match = i;
                    break;
                }
            }
            if (match < 0) {
                active.add(line);
            } else {
                Line previous = active.get(match);
                active.set(match, new Line(line.position(), Math.min(previous.start(), line.start()),
                        Math.max(previous.end(), line.end())));
            }
        }
        merged.addAll(active);
        merged.sort(Comparator.comparingInt(Line::position));
        return merged;
    }

    // Checks whether a horizontal line and a vertical line cross within a 3-pixel tolerance.
    private static boolean intersects(Line h, Line v) {
        int tolerance = 3;
        return v.position() >= h.start() - tolerance && v.position() <= h.end() + tolerance
                && h.position() >= v.start() - tolerance && h.position() <= v.end() + tolerance;
    }

    // Packs a horizontal-vertical intersection's coordinates into a unique 64-bit key.
    private static long crossingKey(Line h, Line v) {
        return ((long) h.position() << 32) | (v.position() & 0xffffffffL);
    }

    // Finds the largest evenly spaced rectangular row-and-column grid formed by intersecting lines.
    private static Grid largestGrid(List<Line> horizontal, List<Line> vertical, int width, int height) {
        int bestRows = 0;
        int bestColumns = 0;
        int left = width, right = 0, top = height, bottom = 0;
        Set<Long> covered = new HashSet<>();
        Set<Integer> rowPositions = new HashSet<>();
        Set<List<Line>> analyzed = new HashSet<>();
        long work = 0;
        for (Line anchor : vertical) {
            List<Line> rows = horizontal.stream().filter(h -> intersects(h, anchor))
                    .sorted(Comparator.comparingInt(Line::position)).toList();
            for (int start = 0; start + 4 < rows.size(); start++) {
                int gap = rows.get(start + 1).position() - rows.get(start).position();
                if (gap < 3) continue;
                int end = start + 2;
                while (end < rows.size()
                        && Math.abs(rows.get(end).position() - rows.get(end - 1).position() - gap)
                        <= Math.max(2, gap / 4)) {
                    end++;
                }
                if (end - start < 5) continue;
                List<Line> run = rows.subList(start, end);
                if (!analyzed.add(List.copyOf(run))) continue;
                work += (long) run.size() * vertical.size() * 2;
                if (work > 1_000_000) return null;
                List<Line> columns = vertical.stream().filter(v -> run.stream().allMatch(h -> intersects(h, v)))
                        .toList();
                if (columns.size() < 3) continue;
                if (run.size() * columns.size() > bestRows * bestColumns) {
                    bestRows = run.size();
                    bestColumns = columns.size();
                }
                top = Math.min(top, run.get(0).position());
                bottom = Math.max(bottom, run.get(run.size() - 1).position());
                for (Line row : run) {
                    rowPositions.add(row.position());
                    for (Line column : columns) {
                        left = Math.min(left, column.position());
                        right = Math.max(right, column.position());
                        covered.add(crossingKey(row, column));
                    }
                }
            }
        }
        double area = covered.isEmpty() ? 0 : (double) (right - left) * (bottom - top) / width / height;
        return new Grid(bestRows, bestColumns, covered, rowPositions, area, left, right, top, bottom);
    }
}
