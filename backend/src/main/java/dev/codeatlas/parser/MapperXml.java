package dev.codeatlas.parser;

import dev.codeatlas.model.Graph.Evidence;
import java.io.StringReader;
import java.util.*;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.stream.*;

/** Validates XML with the JDK parser; a separate lexical index preserves exact source ranges. */
final class MapperXml {
    record Statement(String namespace, String id, String type, String sql, String xml,
                     Evidence evidence, List<String> diagnostics) {}
    record Document(String namespace, List<Statement> statements) {}
    private record Tag(String name, int start, int end, boolean close, boolean empty) {}
    private static final Set<String> STATEMENTS = Set.of("select", "insert", "update", "delete");
    private static final Pattern DOCTYPE = Pattern.compile(
        "<!DOCTYPE\\s+mapper\\s+PUBLIC\\s+([\"'])-//mybatis.org//DTD Mapper 3.0//EN\\1\\s+([\"'])https?://mybatis.org/dtd/mybatis-3-mapper.dtd\\2\\s*>");

    static Document parse(String path, String xml) throws XMLStreamException {
        List<Tag> tags = tags(xml);
        if (tags.isEmpty() || !tags.getFirst().name().equals("mapper")) return null;
        List<Integer> lines = new ArrayList<>();
        lines.add(0);
        var breaks = Pattern.compile("\\R").matcher(xml);
        while (breaks.find()) lines.add(breaks.end());
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setXMLResolver((publicId, systemId, base, namespace) -> { throw new XMLStreamException("XML_EXTERNAL_ENTITY_BLOCKED"); });
        var reader = factory.createXMLStreamReader(new StringReader(xml));
        List<Statement> statements = new ArrayList<>();
        Deque<Tag> stack = new ArrayDeque<>();
        String namespace = null;
        Tag active = null;
        String id = null, type = null;
        StringBuilder text = new StringBuilder();
        Set<String> limitations = new LinkedHashSet<>();
        int cursor = 0;
        try {
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    Tag tag = tags.get(cursor++);
                    if (tag.close() || !tag.name().equals(reader.getLocalName())
                        || (reader.getNamespaceURI() != null && !reader.getNamespaceURI().isEmpty()))
                        throw new XMLStreamException("XML_NAMESPACE_OR_RANGE_UNSUPPORTED");
                    stack.push(tag);
                    if (stack.size() > 128) throw new XMLStreamException("XML_DEPTH_LIMIT");
                    if (stack.size() == 1) {
                        namespace = reader.getAttributeValue(null, "namespace");
                        if (namespace == null || namespace.isBlank() || namespace.contains("${"))
                            throw new XMLStreamException("MAPPER_NAMESPACE_INVALID");
                    } else if (stack.size() == 2 && STATEMENTS.contains(tag.name())) {
                        active = tag; id = reader.getAttributeValue(null, "id"); type = tag.name();
                        text.setLength(0); limitations.clear();
                        if (id == null || id.isBlank() || id.contains(".") || id.contains("${"))
                            throw new XMLStreamException("MAPPER_STATEMENT_ID_INVALID");
                        if (reader.getAttributeValue(null, "databaseId") != null) limitations.add("DATABASE_ID_NOT_EVALUATED");
                        if (reader.getAttributeValue(null, "lang") != null) limitations.add("CUSTOM_LANGUAGE_NOT_EVALUATED");
                        String statementType = reader.getAttributeValue(null, "statementType");
                        if (statementType != null && !Set.of("PREPARED", "STATEMENT").contains(statementType))
                            limitations.add("STATEMENT_TYPE_NOT_EVALUATED");
                        if (reader.getAttributeValue(null, "affectData") != null) limitations.add("AFFECT_DATA_NOT_EVALUATED");
                        for (int i = 0; i < reader.getAttributeCount(); i++)
                            if (reader.getAttributeValue(i).contains("${")) limitations.add("XML_SUBSTITUTION_NOT_EVALUATED");
                    } else if (active != null) {
                        limitations.add(tag.name().equals("include") ? "SQL_FRAGMENT_NOT_EXPANDED" : "DYNAMIC_OR_NESTED_SQL_NOT_EVALUATED");
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    Tag opened = stack.pop();
                    Tag end = opened.empty() ? opened : tags.get(cursor++);
                    if (!opened.name().equals(end.name()) || (!opened.empty() && !end.close()))
                        throw new XMLStreamException("XML_RANGE_MISMATCH");
                    if (active == opened) {
                        String raw = xml.substring(active.start(), end.end());
                        if (raw.length() > 65536) {
                            limitations.add("XML_STATEMENT_PREVIEW_TRUNCATED");
                            raw = raw.substring(0, 65536);
                        }
                        if (text.indexOf("${") >= 0) limitations.add("SQL_SUBSTITUTION_NOT_EVALUATED");
                        if (text.toString().isBlank()) limitations.add("EMPTY_SQL");
                        int startLine = line(lines, active.start()), endLine = line(lines, end.end() - 1);
                        List<String> reasons = new ArrayList<>(limitations);
                        if (endLine - startLine >= 500) reasons.add("XML_EVIDENCE_RANGE_TRUNCATED");
                        statements.add(new Statement(namespace, id, type,
                            limitations.isEmpty() ? text.toString().strip() : null, raw,
                            new Evidence("MAPPER_XML", namespace + "." + id, path, startLine, Math.min(endLine, startLine + 499)), List.copyOf(reasons)));
                        active = null;
                    }
                } else if (event == XMLStreamConstants.ENTITY_REFERENCE) {
                    throw new XMLStreamException("XML_ENTITY_NOT_SUPPORTED");
                } else if (active != null && (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA || event == XMLStreamConstants.SPACE)) {
                    text.append(reader.getText());
                }
            }
            if (cursor != tags.size()) throw new XMLStreamException("XML_RANGE_MISMATCH");
        } finally { reader.close(); }
        return new Document(namespace, List.copyOf(statements));
    }

    private static int line(List<Integer> lines, int offset) {
        int found = Collections.binarySearch(lines, offset);
        return found >= 0 ? found + 1 : -found - 1;
    }

    private static List<Tag> tags(String xml) throws XMLStreamException {
        List<Tag> tags = new ArrayList<>();
        int position = 0;
        while ((position = xml.indexOf('<', position)) >= 0) {
            String marker = xml.startsWith("<!--", position) ? "-->" : xml.startsWith("<![CDATA[", position) ? "]]>"
                : xml.startsWith("<?", position) ? "?>" : null;
            if (marker != null) {
                int end = xml.indexOf(marker, position + 2);
                if (end < 0) throw new XMLStreamException("XML_UNTERMINATED_SECTION");
                position = end + marker.length(); continue;
            }
            int end = position + 1;
            char quote = 0;
            for (; end < xml.length(); end++) {
                char c = xml.charAt(end);
                if (quote != 0) { if (c == quote) quote = 0; }
                else if (c == '\'' || c == '"') quote = c;
                else if (c == '>') break;
            }
            if (end == xml.length()) throw new XMLStreamException("XML_UNTERMINATED_TAG");
            String token = xml.substring(position, ++end);
            if (token.startsWith("<!")) {
                // Only the standard external declaration is accepted, and it is never fetched.
                if (!DOCTYPE.matcher(token).matches()) throw new XMLStreamException("XML_DTD_OR_DECLARATION_BLOCKED");
            } else {
                boolean close = token.startsWith("</");
                int start = close ? 2 : 1, length = start;
                while (length < token.length() && !Character.isWhitespace(token.charAt(length)) && token.charAt(length) != '/' && token.charAt(length) != '>') length++;
                tags.add(new Tag(token.substring(start, length), position, end, close, token.endsWith("/>")));
                if (tags.size() > 50000) throw new XMLStreamException("XML_ELEMENT_LIMIT");
            }
            position = end;
        }
        return tags;
    }
}
