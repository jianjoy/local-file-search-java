package com.claw.util;

import net.sourceforge.pinyin4j.PinyinHelper;
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType;
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat;
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType;
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType;
import net.sourceforge.pinyin4j.format.exception.BadHanyuPinyinOutputFormatCombination;

/**
 * 中文拼音工具：将包含汉字的字符串转换为：
 * <ul>
 *   <li>全拼（无声调），如 "报表" → "baobiao"</li>
 *   <li>首字母缩写，如 "报表" → "bb"</li>
 * </ul>
 * 非汉字字符原样保留（小写化）。
 * 多音字取第一个读音。
 */
public final class PinyinUtil {

    private static final HanyuPinyinOutputFormat FORMAT;

    static {
        FORMAT = new HanyuPinyinOutputFormat();
        FORMAT.setCaseType(HanyuPinyinCaseType.LOWERCASE);
        FORMAT.setToneType(HanyuPinyinToneType.WITHOUT_TONE);
        FORMAT.setVCharType(HanyuPinyinVCharType.WITH_V);
    }

    private PinyinUtil() {}

    /**
     * 将字符串转为全拼（连续无空格），非汉字原样保留（小写）。
     * 例: "报表2024" → "baobiao2024"
     */
    public static String toPinyin(String input) {
        if (input == null || input.isBlank()) return "";
        StringBuilder sb = new StringBuilder(input.length() * 3);
        for (char c : input.toCharArray()) {
            if (isChinese(c)) {
                try {
                    String[] pinyins = PinyinHelper.toHanyuPinyinStringArray(c, FORMAT);
                    if (pinyins != null && pinyins.length > 0) {
                        sb.append(pinyins[0]);
                    } else {
                        sb.append(c); // 无拼音（生僻字），保留原字符
                    }
                } catch (BadHanyuPinyinOutputFormatCombination e) {
                    sb.append(c);
                }
            } else {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    /**
     * 将字符串转为首字母缩写，只提取汉字的首字母。
     * 非汉字字符原样保留（小写）。
     * 例: "报表2024" → "bb2024"
     */
    public static String toInitials(String input) {
        if (input == null || input.isBlank()) return "";
        StringBuilder sb = new StringBuilder(input.length());
        for (char c : input.toCharArray()) {
            if (isChinese(c)) {
                try {
                    String[] pinyins = PinyinHelper.toHanyuPinyinStringArray(c, FORMAT);
                    if (pinyins != null && pinyins.length > 0 && !pinyins[0].isEmpty()) {
                        sb.append(pinyins[0].charAt(0)); // 只取第一个字母
                    } else {
                        // 生僻字无拼音，跳过
                    }
                } catch (BadHanyuPinyinOutputFormatCombination e) {
                    // ignore
                }
            } else {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    /**
     * 生成用于索引的拼音字符串：全拼 + 空格 + 首字母。
     * 两段内容放入同一 TextField，Lucene 会分词为独立 token。
     * 例: "用户报表" → "yonghubaobiao yhbb"
     */
    public static String toPinyinIndex(String input) {
        if (input == null || input.isBlank()) return "";
        String full     = toPinyin(input);
        String initials = toInitials(input);
        if (full.isEmpty()) return "";
        // 全拼和首字母一起，以空格分隔，让 Lucene 把两者都作为 token
        if (initials.equals(full)) return full; // 纯英文不必重复
        return full + " " + initials;
    }

    /**
     * 判断一个字符是否是常见中文汉字（CJK 统一汉字范围）。
     */
    public static boolean containsChinese(String s) {
        if (s == null) return false;
        for (char c : s.toCharArray()) {
            if (isChinese(c)) return true;
        }
        return false;
    }

    /**
     * 判断输入字符串是否为「纯 ASCII + 数字」（即可能是拼音输入）。
     * 用于搜索阶段判断是否需要同时搜索拼音字段。
     */
    public static boolean isAsciiOnly(String s) {
        if (s == null || s.isBlank()) return false;
        for (char c : s.toCharArray()) {
            if (c > 127) return false;
        }
        return true;
    }

    private static boolean isChinese(char c) {
        // CJK Unified Ideographs: \u4E00–\u9FFF
        // CJK Extension A:        \u3400–\u4DBF
        // CJK Compatibility:      \uF900–\uFAFF
        return (c >= '\u4E00' && c <= '\u9FFF')
            || (c >= '\u3400' && c <= '\u4DBF')
            || (c >= '\uF900' && c <= '\uFAFF');
    }
}
