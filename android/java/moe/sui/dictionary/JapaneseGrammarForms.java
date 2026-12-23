// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.dictionary;

import java.util.List;

/**
 * Explain how a dictionary expression is built, without joining adjacent hits.
 * Only annotate confirmed entries after the boundary check. A kana reading
 * alone is insufficient. For example, ように must resolve to 様に, never 陽に.
 */
final class JapaneseGrammarForms {
    private JapaneseGrammarForms() {}

    private static boolean repeatedKana(String word, int end) {
        for (int i = 0; i < end; i++) {
            char c = word.charAt(i);
            if ((c < 'ぁ' || c > 'ゖ') && (c < 'ァ' || c > 'ヺ') && (i == 0 || c != 'ー')) return false;
        }
        return true;
    }

    static <T> JapaneseTap.Choice<T> select(String scan, List<T> hits, JapaneseTap.Rows<T> rows) {
        if (hits.isEmpty()) return null;
        T first = hits.get(0);
        String word = rows.surface(first);
        if (word.length() < 2 || word.length() > 11) return null;
        String lemma = preferredLemma(word);
        if (lemma != null && scan.startsWith(word) && !rows.hasTrace(first)) {
            // Some dictionary expressions also have a real verb or adjective
            // analysis. Show the base word with its complete native trace.
            for (int i = 1; i < hits.size(); ++i) {
                T row = hits.get(i);
                if (!word.equals(rows.surface(row))) break;
                if (lemma.equals(rows.term(row)) && rows.hasTrace(row))
                    return new JapaneseTap.Choice<>(row, word, rows.trace(row));
            }
            return null;
        }
        // Only explain repetitions already present as whole expressions
        // in the dictionary. Never join repeated adjacent dialogue taps.
        int n = word.length();
        boolean repeated = n >= 4 && n % 2 == 0 && word.regionMatches(0, word, n / 2, n / 2)
                && repeatedKana(word, n / 2);
        String trace = repeated ? "繰り返し" : analysis(word, scan);
        if (trace == null || !scan.startsWith(word) || rows.hasTrace(first)) return null;
        for (int i = 0; i < hits.size(); ++i) {
            T row = hits.get(i);
            if (i != 0 && !word.equals(rows.surface(row))) break;
            String term = rows.term(row);
            if ((word.equals(term) || alias(word, term)) && (i == 0 || !rows.hasTrace(row)))
                return new JapaneseTap.Choice<>(row, word, trace);
        }
        return null;
    }

    // Some literal prefixes need a longer explanation. Only use a real
    // base entry. For だったん the first native term can even be 脱炭.
    static <T> JapaneseTap.Choice<T> ending(String scan, String left, List<T> hits, JapaneseTap.Rows<T> rows) {
        if (scan.length() < 2 || "んのなだごほ関でよ".indexOf(scan.charAt(0)) < 0 || hits.isEmpty()) return null;
        // Only consume a short ending when the whole remaining clause matches.
        // Leave だと思う and だなあ intact. Punctuation stays outside the hit.
        if (scan.length() <= 8 && scan.length() < rows.scanLimit()) {
            int end = scan.length();
            while (end > 0 && "。！？!?…．.」』".indexOf(scan.charAt(end - 1)) >= 0) --end;
            String word = end == scan.length() ? scan : scan.substring(0, end);
            switch (word) {
                case "だよ": return literal(hits, rows, "だ", word, "だ＋よ");
                case "だわ": return literal(hits, rows, "だ", word, "だ＋わ");
                case "だな": return literal(hits, rows, "だ", word, "だ＋な");
                case "だね": return literal(hits, rows, "だ", word, "だ＋ね");
                case "だと": return literal(hits, rows, "だ", word, "だ＋と");
                case "だっけ": return literal(hits, rows, "だっけ", word, "だ＋っけ");
                case "だが": return literal(hits, rows, "だが", word, "だ＋が");
                case "んだい": return literal(hits, rows, "んだ", word, "んだ＋い");
                case "んだよな": return literal(hits, rows, "んだ", word, "んだ＋よ＋な");
                case "んだよね": return literal(hits, rows, "んだ", word, "んだ＋よ＋ね");
                case "んだろうか": return literal(hits, rows, "んだ", word, "んだろう＋か");
                case "のだよ": return literal(hits, rows, "のだ", word, "のだ＋よ");
                case "のだね": return literal(hits, rows, "のだ", word, "のだ＋ね");
                case "ですね": return literal(hits, rows, "です", word, "です＋ね");
                case "ですか": return literal(hits, rows, "ですか", word, "です＋か");
                case "ですし": return literal(hits, rows, "です", word, "です＋し");
                case "ですから": return literal(hits, rows, "ですから", word, "です＋から");
                case "んですか": return literal(hits, rows, "んです", word, "んです＋か");
                case "んですね": return literal(hits, rows, "んです", word, "んです＋ね");
                case "よな": return literal(hits, rows, "よな", word, "よ＋な");
                default: break;
            }
        }
        String top = rows.surface(hits.get(0));
        switch (top) {
            case "なのか":
                // 七日 is a real homophone. Only prefer the question in an
                // attached, clause-final position with no preceding date.
                if (!left.isEmpty() && scan.equals("なのか")
                        && "月日らの零〇一二三四五六七八九十".indexOf(left.codePointBefore(left.length())) < 0
                        && !Character.isDigit(left.codePointBefore(left.length())))
                    return literal(hits, rows, "なの", "なのか", "なの＋か");
                return null;
            case "のこ":
                if (scan.startsWith("のこと") && !scan.startsWith("のことば") && !left.isEmpty())
                    return literal(hits, rows, "の", "のこと", "の＋こと");
                return null;
            case "の":
                if (scan.equals("のね")) return literal(hits, rows, "の", "のね", "の＋ね");
                if (scan.startsWith("のほうが") || scan.startsWith("のほうに"))
                    return literal(hits, rows, "の", "のほう", "の＋ほう");
                return null;
            case "なんだか":
                if (scan.startsWith("なんだから"))
                    return literal(hits, rows, "なんだ", "なんだから", "なんだ＋から");
                return null;
            case "んじゃ":
                if (scan.startsWith("んじゃない"))
                    return literal(hits, rows, "んじゃ", "んじゃない", "んじゃ＋ない");
                return null;
            case "なんだ":
                if (scan.startsWith("なんだろう"))
                    return literal(hits, rows, "なんだ", "なんだろう", "なんだろう");
                if (scan.startsWith("なんだけど"))
                    return literal(hits, rows, "なんだ", "なんだけど", "なんだ＋けど");
                if (scan.equals("なんだろ"))
                    return literal(hits, rows, "なんだ", "なんだろ", "なんだろ");
                if (scan.equals("なんだよ"))
                    return literal(hits, rows, "なんだ", "なんだよ", "なんだ＋よ");
                if (scan.equals("なんだね"))
                    return literal(hits, rows, "なんだ", "なんだね", "なんだ＋ね");
                return null;
            case "のだ":
                if (scan.equals("のだろうか"))
                    return literal(hits, rows, "のだ", "のだろうか", "のだろう＋か");
                if (scan.startsWith("のだろう"))
                    return literal(hits, rows, "のだ", "のだろう", "の＋だろう");
                if (scan.equals("のだ"))
                    return literal(hits, rows, "のだ", "のだ", "の＋だ");
                return null;
            case "ほうがいい":
                if (scan.startsWith("ほうがいい"))
                    return literal(hits, rows, "ほうがいい", "ほうがいい", "方＋が＋いい");
                return null;
            case "だったん":
                if (scan.startsWith("だったんだ") || scan.startsWith("だったんで") || scan.startsWith("だったんじゃ"))
                    return literal(hits, rows, "だ", "だったん", "だった＋ん");
                return null;
            case "のかし":
                if (scan.startsWith("のかしら"))
                    return literal(hits, rows, "の", "のかしら", "の＋かしら");
                return null;
            case "んだ":
                if (scan.startsWith("んだろう"))
                    return literal(hits, rows, "んだ", "んだろう", "んだろう");
                if (scan.startsWith("んだけど"))
                    return literal(hits, rows, "んだ", "んだけど", "んだ＋けど");
                if (scan.startsWith("んだから"))
                    return literal(hits, rows, "んだ", "んだから", "んだ＋から");
                if (scan.startsWith("んだって"))
                    return literal(hits, rows, "んだ", "んだって", "んだ＋って");
                if (scan.startsWith("んだもん"))
                    return literal(hits, rows, "んだ", "んだもん", "んだ＋もん");
                if (scan.equals("んだろ"))
                    return literal(hits, rows, "んだ", "んだろ", "んだろ");
                if (scan.equals("んだよ"))
                    return literal(hits, rows, "んだ", "んだよ", "んだ＋よ");
                if (scan.equals("んだぞ"))
                    return literal(hits, rows, "んだ", "んだぞ", "んだ＋ぞ");
                if (scan.equals("んだな"))
                    return literal(hits, rows, "んだ", "んだな", "んだ＋な");
                if (scan.equals("んだね"))
                    return literal(hits, rows, "んだ", "んだね", "んだ＋ね");
                return null;
            case "んです":
                if (scan.equals("んですよ"))
                    return literal(hits, rows, "んです", "んですよ", "んです＋よ");
                return null;
            case "ご一緒":
                if (scan.startsWith("ご一緒に"))
                    return literal(hits, rows, "ご一緒", "ご一緒に", "ご一緒＋に");
                return null;
            case "関係ない":
                if (scan.startsWith("関係ない"))
                    return literal(hits, rows, "関係ない", "関係ない", "関係＋ない");
                return null;
            case "だ":
                if (scan.equals("だよー"))
                    return literal(hits, rows, "だ", "だよー", "だ＋よー");
                if (scan.equals("だよぉ"))
                    return literal(hits, rows, "だ", "だよぉ", "だ＋よぉ");
                if (scan.equals("だぞ"))
                    return literal(hits, rows, "だ", "だぞ", "だ＋ぞ");
                return null;
            case "なので":
                if (scan.startsWith("なので") && !scan.startsWith("なのです") && !scan.startsWith("なのでし"))
                    return literal(hits, rows, "なので", "なので", "な＋ので");
                return null;
            case "だって":
                if (scan.startsWith("だって"))
                    return literal(hits, rows, "だって", "だって", "だ＋って");
                return null;
            case "だい":
                if (scan.equals("だい"))
                    return literal(hits, rows, "だい", "だい", "だ＋い");
                return null;
            default: return null;
        }
    }

    private static <T> JapaneseTap.Choice<T> literal(List<T> hits, JapaneseTap.Rows<T> rows,
            String base, String surface, String trace) {
        for (int i = 0; i < hits.size(); ++i) {
            T row = hits.get(i);
            if (!base.equals(rows.surface(row)) || rows.hasTrace(row)) continue;
            String term = rows.term(row);
            if (base.equals(term) || alias(base, term))
                return new JapaneseTap.Choice<>(row, surface, trace);
        }
        return null;
    }

    private static String preferredLemma(String word) {
        switch (word) {
            case "嬉しそう": case "うれしそう": return "嬉しい";
            case "美味しそう": case "おいしそう": return "美味しい";
            case "楽しそう": return "楽しい";
            case "知らない": return "知る";
            case "変わらない": return "変わる";
            case "信じられない": return "信じる";
            case "構いません": return "構う";
            case "頑張って": case "がんばって": return "頑張る";
            case "急いで": return "急ぐ";
            case "よかったら": return "良い";
            case "ございます": return "ござる";
            case "であります": return "である";
            case "なければ": return "ない";
            case "やってみる": return "やる";
            default: return null;
        }
    }

    private static boolean alias(String word, String term) {
        switch (word) {
            case "すぐに": return "直ぐに".equals(term);
            case "このへん": return "此の辺".equals(term) || "この辺".equals(term);
            case "そのへん": return "其の辺".equals(term) || "その辺".equals(term);
            case "あのへん": return "彼の辺".equals(term) || "あの辺".equals(term);
            case "どのへん": return "何の辺".equals(term) || "どの辺".equals(term);
            case "なんの": return "何の".equals(term);
            case "ほんとに": case "ホントに": return "本当に".equals(term);
            case "ために": return "為に".equals(term) || "爲に".equals(term);
            case "たまるか": return "堪まるか".equals(term);
            case "ひとりで": return "独りで".equals(term) || "一人で".equals(term) || "１人で".equals(term);
            case "わたしたち": return "私たち".equals(term) || "私達".equals(term);
            case "ぼくたち": return "僕たち".equals(term) || "僕達".equals(term);
            case "おれたち": return "俺たち".equals(term) || "俺達".equals(term);
            case "おまえたち": return "お前達".equals(term) || "お前たち".equals(term);
            case "いっしょに": return "一緒に".equals(term);
            case "っていう": return "って言う".equals(term);
            case "かもしんない": return "かも知んない".equals(term);
            case "ありがとうございます": return "有り難うございます".equals(term);
            case "ありがとうございました": return "有り難うございました".equals(term);
            case "じゃないか": return "じゃ無いか".equals(term);
            case "かもしれない": return "かも知れない".equals(term);
            case "ほうがいい": return "方がいい".equals(term);
            case "いつも": return "何時も".equals(term);
            case "という": return "と言う".equals(term);
            case "ようだ": return "様だ".equals(term);
            case "ように": return "様に".equals(term);
            case "ような": return "様な".equals(term);
            case "こういう": return "こう言う".equals(term);
            case "そういう": return "そう言う".equals(term);
            case "ああいう": return "ああ言う".equals(term);
            case "どういう": return "どう言う".equals(term);
            default: return false;
        }
    }

    private static String analysis(String word, String scan) {
        // Avoid annotating the beginning of another construction such as
        // どこ＋から, の＋かな, に＋もっと or よう＋なら.
        char next = word.length() < scan.length() ? scan.charAt(word.length()) : 0;
        switch (word) {
            case "のか":
                if ("もならしわたげんかけ".indexOf(next) >= 0) return null;
                return "の＋か";
            case "かな": case "かなぁ": case "かなあ":
                if ("しりらうえっどい".indexOf(next) >= 0) return null;
                return "か＋な";
            case "ですか":
                if ("らなもしい".indexOf(next) >= 0) return null;
                return "です＋か";
            case "でしょうか":
                if ("らなも".indexOf(next) >= 0) return null;
                return "でしょう＋か";
            case "じゃないか":
                if ("ならもし".indexOf(next) >= 0) return null;
                return "じゃない＋か";
            case "よね":
                return "よ＋ね";
            case "だよね":
                return "だ＋よ＋ね";
            case "わよ":
                return "わ＋よ";
            case "そうね":
                return "そう＋ね";
            case "そうか":
                if ("なもらし".indexOf(next) >= 0) return null;
                return "そう＋か";
            case "そうだ":
                if ("っろけか".indexOf(next) >= 0) return null;
                return "そう＋だ";
            case "なの":
                if ("でかにはだ".indexOf(next) >= 0) return null;
                return "な＋の";
            case "のです":
                return "の＋です";
            case "なんだ":
                if ("っろ".indexOf(next) >= 0) return null;
                return "な＋んだ／何＋だ";
            case "なんです":
                return "な＋んです／何＋です";
            case "んじゃ":
                if ("あっ".indexOf(next) >= 0) return null;
                return "ん＋じゃ";
            case "ではない":
                return "では＋ない";
            case "でもない":
                return "で＋も＋ない";
            case "かも":
                if ("うしめ".indexOf(next) >= 0) return null;
                return "か＋も";
            case "かもしれない": case "かも知れない":
                return "かも＋しれない";
            case "だから":
                return "だ＋から";
            case "だけど":
                return "だ＋けど";
            case "だが":
                return "だ＋が";
            case "ですが":
                return "です＋が";
            case "なのに":
                return "な＋のに";
            case "のに":
                return "の＋に";
            case "でも":
                return "で＋も";
            case "では":
                if ("なじし".indexOf(next) >= 0) return null;
                return "で＋は";
            case "には":
                if ("じしまいっなさるずた".indexOf(next) >= 0) return null;
                return "に＋は";
            case "とは":
                if ("じしなっ".indexOf(next) >= 0) return null;
                return "と＋は";
            case "にも":
                if ("うっらんどちつのと".indexOf(next) >= 0) return null;
                return "に＋も";
            case "よりも":
                return "より＋も";
            case "とか":
                if ("なもらんがきけ".indexOf(next) >= 0) return null;
                return "と＋か";
            case "という": case "と言う":
                return "と＋いう";
            case "こういう": case "こう言う": case "そういう": case "そう言う": case "ああいう": case "ああ言う":
            case "どういう": case "どう言う":
                return "こそあど＋いう";
            case "それじゃ": case "それじゃあ":
                return "それ＋じゃ";
            case "それなら":
                return "それ＋なら";
            case "これで": case "それで":
                if ("すし".indexOf(next) >= 0) return null;
                return "指示語＋で";
            case "それでも":
                return "それ＋でも";
            case "これから": case "それから":
                return "指示語＋から";
            case "実は":
                return "実＋は";
            case "ように": case "様に":
                return "よう＋に";
            case "ような": case "様な":
                if (next == 'ら') return null;
                return "よう＋な";
            case "ようだ": case "様だ":
                if ("っろ".indexOf(next) >= 0) return null;
                return "よう＋だ";
            case "みたいな":
                if (next == 'ら') return null;
                return "みたい＋な";
            case "みたいだ":
                if ("っろ".indexOf(next) >= 0) return null;
                return "みたい＋だ";
            case "何か": case "誰か": case "どこか": case "どれか": case "どっちか":
                if ("らなもしい".indexOf(next) >= 0) return null;
                return "疑問語＋か";
            case "何も": case "誰も": case "どこも": case "どれも": case "いつも":
                return "疑問語＋も";
            case "何でも": case "誰でも": case "どこでも": case "いつでも": case "どれでも":
                return "疑問語＋でも";
            case "一緒に": case "いっしょに":
                return "一緒＋に";
            case "一人で": case "自分で": case "ひとりで":
                if ("すし".indexOf(next) >= 0) return null;
                return "名詞＋で";
            case "今まで": case "そこまで": case "これまで":
                return "名詞＋まで";
            case "時に": case "先に": case "後に":
                return "時点＋に";
            case "勝手に": case "本当に": case "確かに": case "急に": case "別に":
                return "な形容詞＋に";
            case "すぐに": case "直ぐに":
                return "すぐ＋に";
            case "方がいい": case "ほうがいい": case "方が良い":
                return "方＋が＋いい";
            case "そうだね": return "そう＋だ＋ね";
            case "そうですね": return "そう＋です＋ね";
            case "そうかも": return "そう＋かも";
            case "そうなの": return "そう＋な＋の";
            case "これだけ": case "それだけ": case "あれだけ": return "指示語＋だけ";
            case "これも": case "それも": case "あれも": return "指示語＋も";
            case "これが": case "それが": case "あれが": return "指示語＋が";
            case "こうやって": case "そうやって": case "どうやって": case "ああやって":
                return "こそあど＋やって";
            case "こんなに": case "そんなに": case "あんなに": case "どんなに": return "程度＋に";
            case "これまでに": case "それまでに": return "まで＋に";
            case "しかない": return "しか＋ない";
            case "ことになる": return "こと＋に＋なる";
            case "気になる": return "気＋に＋なる";
            case "はずがない": return "はず＋が＋ない";
            case "ことはない": return "こと＋は＋ない";
            case "やるな": return "やる＋な";
            case "かなー": case "かな〜": return "か＋な";
            case "かもね": return "かも＋ね";
            case "だよな": return "だ＋よ＋な";
            case "ものか": case "もんか": return "もの＋か";
            case "かね": case "かねえ": case "かねぇ": return "か＋ね";
            case "でしょう": return "です＋推量";
            case "ので": return "の＋で";
            case "のだ": return "の＋だ";
            case "であれば": return "で＋あれば";
            case "といって": case "と言って": return "と＋言って";
            case "というのは": case "と言うのは": return "という＋の＋は";
            case "それに": case "これに": case "あれに": return "指示語＋に";
            case "他に": case "ほかに": return "ほか＋に";
            case "誰にも": case "何にも": case "どこにも": return "疑問語＋にも";
            case "なんの": return "疑問語＋の";
            case "ホントに": case "ほんとに": return "な形容詞＋に";
            case "今の": case "前の": case "次の": return "時点＋の";
            case "ために": case "為に": return "ため＋に";
            case "よな": return "よ＋な";
            case "たまるか": case "堪まるか": return "たまる＋か";
            case "このへん": case "そのへん": case "どのへん": case "あのへん":
            case "この辺": case "その辺": case "どの辺": case "あの辺":
                if (next == 'な') return null;
                return "指示語＋辺";
            case "誰が": case "何が": case "どれが": return "疑問語＋が";
            case "何の": case "誰の": return "疑問語＋の";
            case "このまま": case "そのまま": case "あのまま": return "指示語＋まま";
            case "こうして": case "そうして": case "どうして": case "ああして":
                return "こそあど＋して";
            case "今から": case "後から": case "さっきから": return "時点＋から";
            case "お店": case "お花": case "お話": case "お茶": case "お金": case "お水": case "お酒":
            case "お菓子": case "お弁当": case "お風呂": case "お仕事": case "お名前": case "お時間":
            case "お友達": case "お客様": case "お兄さん": case "お姉さん": case "お父さん": case "お母さん":
                return "お＋名詞";
            case "これ以上": case "それ以上": case "あれ以上": return "指示語＋以上";
            case "彼ら": case "彼等": return "代名詞＋ら";
            case "ぼくたち": case "わたしたち": case "おれたち": case "おまえたち":
            case "お前たち": case "お前達":
            case "私達": case "私たち": case "僕達": case "僕たち": case "俺達": case "俺たち": case "彼達":
            case "彼たち": case "彼女達": case "彼女たち": case "君達": case "君たち": case "あなた達": case "あなたたち":
                return "代名詞＋たち";
            case "かもしんない": case "かも知んない":
                return "かも＋しんない";
            case "っていう": case "って言う":
                return "って＋いう";
            case "どうしたの":
                return "どう＋した＋の";
            case "ありがとうございます":
                return "ありがとう＋ございます";
            case "ありがとうございました":
                return "ありがとう＋ございました";
            default: return null;
        }
    }

    public static String description(String name) {
        switch (name) {
            case "繰り返し": return "The repeated sound forms a single dictionary expression (reduplication)";
            case "なの＋か": return "か turns explanatory なの into a question";
            case "の＋こと": return "の connects the preceding noun to こと, the matter or person in question";
            case "の＋ほう": return "の links the preceding word to ほう, a side or alternative";
            case "の＋ね": return "Explanatory の with ね seeking confirmation";
            case "そう＋だ＋ね": case "そう＋です＋ね": return "そう means that way, followed by the copula and ね for agreement";
            case "そう＋かも": return "そう with tentative かも means that may be so";
            case "そう＋な＋の": return "そう followed by linking な and explanatory の";
            case "指示語＋だけ": return "だけ limits the amount to what is indicated";
            case "指示語＋も": return "も adds the indicated thing";
            case "指示語＋が": return "が marks the indicated thing as subject";
            case "こそあど＋やって": return "A word indicating manner followed by the て-form of やる";
            case "程度＋に": return "に turns the degree expression into an adverb";
            case "まで＋に": return "までに sets a deadline or limit";
            case "しか＋ない": return "しか with the negative ない excludes alternatives";
            case "こと＋に＋なる": return "こと makes a noun of the preceding clause and になる gives the outcome";
            case "気＋に＋なる": return "気 refers to the mind or attention, になる indicates a change";
            case "はず＋が＋ない": return "が marks はず as what ない denies, ruling out the possibility";
            case "こと＋は＋ない": return "は singles out the nominalized action and ない negates it";
            case "やる＋な": return "な after やる can prohibit an action or express admiration";
            case "かも＋ね": return "かも marks possibility and ね invites agreement";
            case "だ＋よ＋な": return "The copula with emphatic よ and agreement-seeking な";
            case "もの＋か": return "もの or its contraction もん followed by rhetorical か";
            case "か＋ね": return "Question particle か followed by an appeal for agreement";
            case "です＋推量": return "Tentative or confirmation-seeking form of です";
            case "の＋で": return "ので introduces a reason, with の linking the clause to で";
            case "で＋あれば": return "Conditional form of the copula である";
            case "と＋言って": return "Quotative と with the て-form of 言う";
            case "という＋の＋は": return "という names what の turns into a topic marked by は";
            case "指示語＋に": return "に indicates a target or an addition";
            case "ほか＋に": return "に marks what is outside or in addition to the previous item";
            case "疑問語＋にも": return "に marks a target or place and も extends the scope";
            case "時点＋の": return "の links a time or sequence word to the following noun";
            case "ため＋に": return "ため marks a purpose, benefit or cause, with に linking it to the action";
            case "よ＋な": return "よ adds emphasis and な seeks agreement or reflects aloud";
            case "たまる＋か": return "か makes たまる (stand or endure) a rhetorical refusal";
            case "指示語＋辺": return "辺 means the vicinity indicated by the preceding word";
            case "疑問語＋が": return "が marks the question word as the subject";
            case "疑問語＋の": return "の links the question word to the following noun";
            case "指示語＋まま": return "まま keeps the indicated state unchanged";
            case "こそあど＋して": return "A word for how something is done plus して, the て-form of する";
            case "時点＋から": return "から marks the starting time";
            case "お＋名詞": return "お adds politeness or familiarity to the noun";
            case "指示語＋以上": return "以上 gives the indicated amount as a lower bound";
            case "代名詞＋ら": return "ら marks a group";
            case "の＋か": return "の presents the situation and か asks about it";
            case "か＋な": return "A question with reflective な, often meaning “I wonder”";
            case "です＋か": return "か turns the polite statement into a question";
            case "でしょう＋か": return "か makes でしょう a tentative, polite question";
            case "じゃない＋か": return "A negative question, often asking for agreement or expressing surprise";
            case "よ＋ね": return "よ asserts the point and ね seeks agreement";
            case "だ＋よ＋ね": return "A plain assertion with よ and a request for agreement with ね";
            case "わ＋よ": return "Sentence-final わ and よ add emphasis";
            case "そう＋ね": return "ね invites agreement or gives そう a reflective tone";
            case "そう＋か": return "A question with そう, often expressing realization";
            case "そう＋だ": return "だ makes そう a statement. Depending on the context, そう can indicate appearance, hearsay, or agreement";
            case "な＋の": return "な links a noun or な-adjective to explanatory の";
            case "の＋です": return "A polite explanation with の followed by です";
            case "な＋んだ／何＋だ": return "な links to explanatory んだ. With 何, it can instead mean “what is it?”";
            case "な＋んです／何＋です": return "な links to polite explanatory んです. With 何, this can ask what something is";
            case "ん＋じゃ": return "Spoken のでは, with の shortened to ん and では to じゃ";
            case "では＋ない": return "ない negates the copula, giving the plain negative of だ";
            case "で＋も＋ない": return "も adds emphasis or the sense of “either” to a negative statement";
            case "か＋も": return "Short for かもしれない, expressing possibility";
            case "かも＋しれない": return "A tentative possibility, with 知れる in the negative";
            case "だ＋から": return "から gives a reason or introduces its consequence, “so”";
            case "だ＋けど": return "けど adds contrast or leaves the next thought implied";
            case "だ＋が": return "が connects the statement to a contrasting or qualifying thought";
            case "です＋が": return "が adds contrast or introduces a point politely";
            case "な＋のに": return "な links a noun or な-adjective to のに, meaning “even though”";
            case "の＋に": return "のに can mark contrast. Before a purpose or use, の turns a clause into a noun and に marks its role";
            case "で＋も": return "も can add “also” or “even” to で. As a conjunction, でも means “but”";
            case "で＋は": return "は highlights or contrasts what で marks. As a transition, では can mean “well then”";
            case "に＋は": return "は makes the target, place, or purpose marked by に a topic or contrast";
            case "と＋は": return "は singles out what と marks, often the term being defined";
            case "に＋も": return "も adds “also” or “even” to what に marks";
            case "より＋も": return "も emphasizes the comparison marked by より";
            case "と＋か": return "と and か can introduce an example, a list, or an uncertain quotation";
            case "と＋いう": return "と marks what is said or what something is called";
            case "こそあど＋いう": return "いう links こう, そう, ああ or どう to a noun to describe or ask about its kind";
            case "それ＋じゃ": return "Spoken それでは, often used to move on or say goodbye";
            case "それ＋なら": return "なら takes the previous point as a condition, “if so”";
            case "指示語＋で": return "で marks the means or circumstance. それで can also introduce a consequence";
            case "それ＋でも": return "でも keeps the previous situation in view while introducing a contrast";
            case "指示語＋から": return "から marks a starting point in time or a transition to what follows";
            case "実＋は": return "は introduces the actual situation as a topic, “in fact”";
            case "よう＋に": return "に gives よう an adverbial role, expressing manner, a model, or a goal";
            case "よう＋な": return "な connects よう to a noun to describe a resemblance";
            case "よう＋だ": return "だ turns よう into a statement about an impression or resemblance";
            case "みたい＋な": return "な links みたい to the noun being compared";
            case "みたい＋だ": return "だ makes みたい a statement of resemblance or appearance";
            case "疑問語＋か": return "か makes a question word indefinite, as in 誰か “someone”";
            case "疑問語＋も": return "も extends the meaning to all possibilities, or none with a negative verb";
            case "疑問語＋でも": return "でも allows any choice, as in 誰でも “anyone”";
            case "一緒＋に": return "に makes 一緒 describe how an action is done, “together”";
            case "名詞＋で": return "で describes doing something alone or by oneself";
            case "名詞＋まで": return "まで marks a limit in time, place, or degree";
            case "時点＋に": return "に marks when something happens";
            case "な形容詞＋に": return "Adverbial form of a な-adjective";
            case "すぐ＋に": return "に reinforces すぐ as an adverb, meaning right away or nearby";
            case "方＋が＋いい": return "が singles out the preferable alternative, often giving advice";
            case "代名詞＋たち": return "たち marks a group including the person named";
            case "かも＋しんない": return "Spoken かもしれない, with れ shortened to ん";
            case "って＋いう": return "って is the spoken quotation marker in place of と";
            case "どう＋した＋の": return "の asks for an explanation of what happened";
            case "ありがとう＋ございます": return "ございます makes the thanks polite";
            case "ありがとう＋ございました": return "The polite past form of ございます thanks someone for something already done";
            case "なんだ＋から": return "から gives a reason after explanatory なんだ";
            case "んじゃ＋ない": return "Spoken のではない. It can deny an explanation or ask for confirmation";
            case "なんだろう": return "The ending だろう adds uncertainty to なんだ, often “I wonder what it is”";
            case "なんだ＋けど": return "けど adds contrast or softens an explanation after a noun or な-adjective";
            case "のだろう＋か": return "か turns the tentative explanation into a question";
            case "だった＋ん": return "Past だった followed by explanatory ん, short for の";
            case "の＋かしら": return "かしら adds a tentative question or a sense of wondering to の";
            case "なんだろ": return "Shortened なんだろう, often “I wonder what it is”";
            case "んだろう": return "Tentative だろう in place of だ in the explanatory んだ";
            case "の＋だろう": return "Explanatory の followed by tentative だろう, often expressing a question to oneself";
            case "んだ＋けど": return "けど adds contrast to a spoken explanation or leaves the next thought implied";
            case "んだ＋から": return "から presents the explanation as a reason";
            case "んだ＋って": return "って marks the explanation as quoted or repeated speech";
            case "んだ＋もん": return "Casual もの shortened to もん gives a reason or justification";
            case "なんだ＋よ": return "よ emphasizes an explanation or a question with 何だ";
            case "んです＋よ": return "よ emphasizes a polite explanation";
            case "なんだ＋ね": return "ね seeks agreement or shows understanding after なんだ";
            case "ご一緒＋に": return "に marks how something is done. ご makes 一緒 polite";
            case "関係＋ない": return "ない indicates that a connection or relevance is absent";
            case "んだろ": return "Casual んだろう with the last vowel shortened";
            case "んだ＋よ": return "よ emphasizes a spoken explanation";
            case "んだ＋ぞ": return "ぞ gives a spoken explanation forceful emphasis";
            case "んだ＋な": return "な adds reflection or emphasis to a spoken explanation";
            case "んだ＋ね": return "ね seeks agreement or shows understanding of an explanation";
            case "だ＋よー": return "よ adds emphasis and ー draws out the final vowel";
            case "だ＋よぉ": return "よ adds emphasis and ぉ draws out the final vowel";
            case "な＋ので": return "な links a noun or な-adjective to the reason marker ので";
            case "だ＋って": return "って can quote a plain statement. だって can also mean “even”, “but”, or “because”";
            case "だ＋ぞ": return "ぞ adds forceful emphasis to a plain statement";
            case "だ＋と": return "と quotes a statement, often echoing it in surprise at the end of a sentence";
            case "だ＋い": return "In a casual question, い adds emphasis to だ";
            case "だ＋よ": return "The plain copula だ followed by emphatic よ";
            case "の＋だ": return "の presents the situation and だ makes it an explanation";
            case "だ＋わ": return "わ gives a plain statement a personal, often emphatic tone";
            case "だ＋な": return "な adds reflection or a request for agreement to a plain statement";
            case "だ＋ね": return "ね invites agreement with a plain statement";
            case "だ＋っけ": return "っけ signals that the speaker is trying to remember or confirm something";
            case "んだ＋い": return "い adds emphasis to an informal question with explanatory んだ";
            case "んだ＋よ＋な": return "よ emphasizes the explanation and な seeks agreement or reflects aloud";
            case "んだ＋よ＋ね": return "よ stresses the explanation and ね invites agreement";
            case "んだろう＋か": return "か turns a tentative explanation into a question, often “I wonder”";
            case "のだ＋よ": return "よ emphasizes the explanation expressed by のだ";
            case "のだ＋ね": return "ね invites agreement with the explanation expressed by のだ";
            case "です＋ね": return "ね invites agreement with a polite statement";
            case "です＋し": return "し adds a reason or point to a polite statement, often leaving another implied";
            case "です＋から": return "から presents a polite statement as a reason";
            case "んです＋か": return "か makes a polite question asking for an explanation";
            case "んです＋ね": return "ね seeks agreement or signals understanding after a polite explanation";
            default: return name;
        }
    }
}
