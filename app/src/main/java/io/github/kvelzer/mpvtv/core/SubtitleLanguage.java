// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.Set;

/** Pure language parsing, sidecar tag detection, and default subtitle selection priority. */
public final class SubtitleLanguage {
  private static final Set<String> ISO1 = new HashSet<>();
  private static final Map<String, String> ISO2_TO_ISO1 = new HashMap<>();

  static {
    for (String code : Locale.getISOLanguages()) {
      String canonical = canonicalIso1(code);
      if (canonical.length() == 2) {
        ISO1.add(canonical);
        try {
          String iso3 = new Locale(code).getISO3Language().toLowerCase(Locale.US);
          if (iso3.length() == 3) ISO2_TO_ISO1.put(iso3, canonical);
        } catch (MissingResourceException ignored) { }
      }
    }
    ISO1.add("in");
    ISO1.add("iw");
    ISO1.add("ji");
    // Standard ISO 639-2/B bibliographic aliases alongside ISO 639-2/T.
    String[][] bibliographic = {
        {"alb", "sq"}, {"arm", "hy"}, {"baq", "eu"}, {"bur", "my"}, {"chi", "zh"},
        {"cze", "cs"}, {"dut", "nl"}, {"fre", "fr"}, {"geo", "ka"}, {"ger", "de"},
        {"gre", "el"}, {"ice", "is"}, {"mac", "mk"}, {"mao", "mi"}, {"may", "ms"},
        {"per", "fa"}, {"rum", "ro"}, {"slo", "sk"}, {"tib", "bo"}, {"wel", "cy"},
    };
    for (String[] pair : bibliographic) ISO2_TO_ISO1.put(pair[0], pair[1]);
  }

  private SubtitleLanguage() { }

  public static final class Candidate {
    public final String key;
    public final boolean external;
    public final Locale language;
    public final int priority;

    public Candidate(String key, boolean external, Locale language, int priority) {
      this.key = key;
      this.external = external;
      this.language = language;
      this.priority = priority;
    }
  }

  private static String canonicalIso1(String code) {
    if (code == null) return "";
    String lower = code.trim().toLowerCase(Locale.US);
    if ("in".equals(lower)) return "id";
    if ("iw".equals(lower)) return "he";
    if ("ji".equals(lower)) return "yi";
    return lower;
  }

  public static String canonicalLanguage(String code) {
    if (code == null) return "";
    String lower = code.trim().toLowerCase(Locale.US);
    if (lower.isEmpty() || "und".equals(lower) || "unknown".equals(lower)) return "";
    if (lower.length() == 3) {
      String mapped = ISO2_TO_ISO1.get(lower);
      if (mapped != null) return mapped;
    }
    return canonicalIso1(lower);
  }

  private static boolean isKnownLanguageCode(String code) {
    if (code == null) return false;
    String lower = code.trim().toLowerCase(Locale.US);
    if (lower.length() == 2) return ISO1.contains(lower);
    if (lower.length() == 3) return ISO2_TO_ISO1.containsKey(lower);
    return false;
  }

  private static boolean isAsciiLetters(String text) {
    if (text == null || text.isEmpty()) return false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) return false;
    }
    return true;
  }

  public static Locale parseLocale(String raw) {
    if (raw == null) return null;
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) return null;
    String[] parts = trimmed.split("[_\\-]");
    if (parts.length == 0) return null;
    String lang = canonicalLanguage(parts[0]);
    if (lang.isEmpty()) return null;
    String country = parts.length > 1 ? parts[1].trim().toUpperCase(Locale.US) : "";
    String variant = parts.length > 2 ? parts[2].trim() : "";
    return new Locale(lang, country, variant);
  }

  public static List<Locale> parsePreferred(String configured, Locale systemDefault) {
    LinkedHashMap<String, Locale> ordered = new LinkedHashMap<>();
    if (configured != null && !configured.trim().isEmpty()) {
      for (String token : configured.trim().split("[\\s,\\.]+")) {
        Locale parsed = parseLocale(token);
        if (parsed != null) addUniqueLocale(ordered, parsed);
      }
    }
    if (systemDefault != null) {
      String sysLang = canonicalLanguage(systemDefault.getLanguage());
      if (!sysLang.isEmpty()) {
        String country = systemDefault.getCountry() == null ? "" : systemDefault.getCountry().toUpperCase(Locale.US);
        String variant = systemDefault.getVariant() == null ? "" : systemDefault.getVariant();
        addUniqueLocale(ordered, new Locale(sysLang, country, variant));
        if (!country.isEmpty() || !variant.isEmpty()) {
          addUniqueLocale(ordered, new Locale(sysLang));
        }
      }
    }
    return new ArrayList<>(ordered.values());
  }

  private static void addUniqueLocale(Map<String, Locale> ordered, Locale locale) {
    String key = canonicalLanguage(locale.getLanguage()) + "|"
        + (locale.getCountry() == null ? "" : locale.getCountry().toUpperCase(Locale.US)) + "|"
        + (locale.getVariant() == null ? "" : locale.getVariant());
    if (!ordered.containsKey(key)) ordered.put(key, locale);
  }

  public static boolean matches(Locale preferred, Locale candidate) {
    if (preferred == null || candidate == null) return false;
    String prefCountry = preferred.getCountry() == null ? "" : preferred.getCountry().toUpperCase(Locale.US);
    String candCountry = candidate.getCountry() == null ? "" : candidate.getCountry().toUpperCase(Locale.US);
    if (!prefCountry.equals(candCountry)) return false;
    String prefLang = canonicalLanguage(preferred.getLanguage());
    String candLang = canonicalLanguage(candidate.getLanguage());
    return !prefLang.isEmpty() && prefLang.equals(candLang);
  }

  /** Extracts a recognized language locale from a single dot-separated sidecar tag (<stem>.<lang>.<ext>). */
  public static Locale fromSidecarName(String mediaName, String subtitleName) {
    if (mediaName == null || subtitleName == null) return null;
    int mediaDot = mediaName.lastIndexOf('.');
    String mediaStem = mediaDot > 0 ? mediaName.substring(0, mediaDot) : mediaName;
    int subDot = subtitleName.lastIndexOf('.');
    if (subDot <= mediaStem.length() + 1) return null;
    if (!subtitleName.regionMatches(true, 0, mediaStem, 0, mediaStem.length())) return null;
    if (subtitleName.charAt(mediaStem.length()) != '.') return null;
    int nextDot = subtitleName.indexOf('.', mediaStem.length() + 1);
    if (nextDot != subDot) return null;
    String tag = subtitleName.substring(mediaStem.length() + 1, subDot);
    if ((tag.length() == 2 || tag.length() == 3) && isAsciiLetters(tag) && isKnownLanguageCode(tag)) {
      return parseLocale(tag);
    }
    int sep = tag.indexOf('-');
    if (sep < 0) sep = tag.indexOf('_');
    if (sep > 0 && sep == tag.lastIndexOf(tag.charAt(sep))) {
      String langPart = tag.substring(0, sep);
      String regionPart = tag.substring(sep + 1);
      if ((langPart.length() == 2 || langPart.length() == 3) && regionPart.length() == 2
          && isAsciiLetters(langPart) && isAsciiLetters(regionPart) && isKnownLanguageCode(langPart)) {
        return parseLocale(tag);
      }
    }
    return null;
  }

  public static Locale fromTrackLanguage(String rawLanguage) {
    if (rawLanguage == null) return null;
    String trimmed = rawLanguage.trim();
    if (trimmed.isEmpty() || "und".equalsIgnoreCase(trimmed) || "unknown".equalsIgnoreCase(trimmed)) {
      return null;
    }
    int comma = trimmed.indexOf(',');
    if (comma > 0) trimmed = trimmed.substring(0, comma).trim();
    return parseLocale(trimmed);
  }

  public static int externalFormatPriority(String subtitleName) {
    String ext = SubtitleRepository.extension(subtitleName);
    if ("ass".equals(ext) || "ssa".equals(ext)) return 5;
    return 3;
  }

  public static int embeddedTrackPriority(boolean forced, String codec) {
    if (forced) return 6;
    if (codec != null) {
      String lower = codec.toLowerCase(Locale.US);
      if (lower.contains("ass") || lower.contains("ssa")) return 5;
      if (lower.contains("subrip") || lower.contains("srt") || lower.contains("webvtt")
          || lower.contains("mov_text") || lower.contains("text")) return 3;
    }
    return 3;
  }

  /**
   * Selects one default track key in strict 6-tier priority:
   * 1. Preferred-language external track
   * 2. Untagged (null-language) external track
   * 3. Preferred-language embedded track
   * 4. Untagged (null-language) embedded track
   * 5. Any external track
   * 6. Any embedded track
   * Within external and embedded pools, higher format priority wins while equal priority preserves discovery order.
   */
  public static String selectDefaultKey(List<Candidate> candidates, List<Locale> preferredLocales) {
    if (candidates == null || candidates.isEmpty()) return null;
    List<Candidate> external = new ArrayList<>();
    List<Candidate> embedded = new ArrayList<>();
    for (Candidate c : candidates) {
      if (c == null || c.key == null) continue;
      if (c.external) external.add(c);
      else embedded.add(c);
    }
    Comparator<Candidate> byPriorityDesc = (a, b) -> Integer.compare(b.priority, a.priority);
    Collections.sort(external, byPriorityDesc);
    Collections.sort(embedded, byPriorityDesc);

    List<Locale> prefs = preferredLocales == null ? Collections.<Locale>emptyList() : preferredLocales;
    for (Locale pref : prefs) {
      for (Candidate c : external) if (matches(pref, c.language)) return c.key;
    }
    for (Candidate c : external) if (c.language == null) return c.key;
    for (Locale pref : prefs) {
      for (Candidate c : embedded) if (matches(pref, c.language)) return c.key;
    }
    for (Candidate c : embedded) if (c.language == null) return c.key;
    if (!external.isEmpty()) return external.get(0).key;
    if (!embedded.isEmpty()) return embedded.get(0).key;
    return null;
  }

  /** Appends source path in parentheses only when two or more entries share an identical display name. */
  public static List<String> disambiguateLabels(List<String> baseNames, List<String> paths) {
    Map<String, Integer> counts = new HashMap<>();
    for (String name : baseNames) {
      String key = name == null ? "" : name;
      Integer prev = counts.get(key);
      counts.put(key, prev == null ? 1 : prev + 1);
    }
    List<String> result = new ArrayList<>(baseNames.size());
    for (int i = 0; i < baseNames.size(); i++) {
      String name = baseNames.get(i) == null ? "" : baseNames.get(i);
      String path = paths != null && i < paths.size() ? paths.get(i) : null;
      Integer count = counts.get(name);
      if (count != null && count > 1 && path != null && !path.isEmpty()) {
        result.add(name + " (" + path + ")");
      } else {
        result.add(name);
      }
    }
    return result;
  }
}
