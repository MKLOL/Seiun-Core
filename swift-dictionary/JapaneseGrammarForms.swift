// SPDX-License-Identifier: GPL-3.0-or-later

import CHoshiDicts
import Foundation

nonisolated extension JapaneseTap {
    /// Explain a complete dictionary expression without joining adjacent hits.
    /// Require the written entry (ように → 様に, never 陽に) and avoid a partial continuation.
    static func grammarForm(top: String, scan: String, hits: [LookupResult]) -> LookupResult? {
        guard (2...11).contains(top.utf16.count) else { return nil }
        let step: Step
        let lemma: String
        switch top {
        case "嬉しそう", "うれしそう": lemma = "嬉しい"
        case "美味しそう", "おいしそう": lemma = "美味しい"
        case "楽しそう": lemma = "楽しい"
        case "知らない": lemma = "知る"
        case "変わらない": lemma = "変わる"
        case "信じられない": lemma = "信じる"
        case "構いません": lemma = "構う"
        case "頑張って", "がんばって": lemma = "頑張る"
        case "急いで": lemma = "急ぐ"
        case "よかったら": lemma = "良い"
        case "ございます": lemma = "ござる"
        case "であります": lemma = "である"
        case "なければ": lemma = "ない"
        case "やってみる": lemma = "やる"
        default: lemma = ""
        }
        if !lemma.isEmpty {
            guard scan.hasPrefix(top), hits.first?.trace.isEmpty == true else { return nil }
            for row in hits.dropFirst() {
                guard matched(row) == top else { break }
                if expression(row) == lemma, !row.trace.isEmpty { return row }
            }
            return nil
        }
        func followedBy(_ letters: String) -> Bool {
            guard let character = scan.dropFirst(top.count).first else { return false }
            return letters.contains(character)
        }
        // Only annotate a repetition already present as a single native entry.
        // Never concatenate two adjacent words to create one.
        let length = top.utf16.count
        switch top {
        case _ where length >= 4 && length.isMultiple(of: 2) &&
            top.first != "ー" && top.utf16.prefix(length / 2).allSatisfy({
                (0x3041...0x3096).contains($0) || (0x30A1...0x30FA).contains($0) || $0 == 0x30FC
            }) &&
            top.utf16.prefix(length / 2).elementsEqual(top.utf16.suffix(length / 2)):
            step = Step("繰り返し", "The repeated sound forms a single dictionary expression (reduplication)")
        case "のか":
            if followedBy("もならしわたげんかけ") { return nil }
            step = Step("の＋か", "の presents the situation and か asks about it")
        case "かな", "かなぁ", "かなあ":
            if followedBy("しりらうえっどい") { return nil }
            step = Step("か＋な", "A question with reflective な, often meaning “I wonder”")
        case "ですか":
            if followedBy("らなもしい") { return nil }
            step = Step("です＋か", "か turns the polite statement into a question")
        case "でしょうか":
            if followedBy("らなも") { return nil }
            step = Step("でしょう＋か", "か makes でしょう a tentative, polite question")
        case "じゃないか":
            if followedBy("ならもし") { return nil }
            step = Step("じゃない＋か", "A negative question, often asking for agreement or expressing surprise")
        case "よね":
            step = Step("よ＋ね", "よ asserts the point and ね seeks agreement")
        case "だよね":
            step = Step("だ＋よ＋ね", "A plain assertion with よ and a request for agreement with ね")
        case "わよ":
            step = Step("わ＋よ", "Sentence-final わ and よ add emphasis")
        case "そうね":
            step = Step("そう＋ね", "ね invites agreement or gives そう a reflective tone")
        case "そうか":
            if followedBy("なもらし") { return nil }
            step = Step("そう＋か", "A question with そう, often expressing realization")
        case "そうだ":
            if followedBy("っろけか") { return nil }
            step = Step("そう＋だ", "だ makes そう a statement. Depending on the context, そう can indicate appearance, hearsay, or agreement")
        case "なの":
            if followedBy("でかにはだ") { return nil }
            step = Step("な＋の", "な links a noun or な-adjective to explanatory の")
        case "のです":
            step = Step("の＋です", "A polite explanation with の followed by です")
        case "なんだ":
            if followedBy("っろ") { return nil }
            step = Step("な＋んだ／何＋だ", "な links to explanatory んだ. With 何, it can instead mean “what is it?”")
        case "なんです":
            step = Step("な＋んです／何＋です", "な links to polite explanatory んです. With 何, this can ask what something is")
        case "んじゃ":
            if followedBy("あっ") { return nil }
            step = Step("ん＋じゃ", "Spoken のでは, with の shortened to ん and では to じゃ")
        case "ではない":
            step = Step("では＋ない", "ない negates the copula, giving the plain negative of だ")
        case "でもない":
            step = Step("で＋も＋ない", "も adds emphasis or the sense of “either” to a negative statement")
        case "かも":
            if followedBy("うしめ") { return nil }
            step = Step("か＋も", "Short for かもしれない, expressing possibility")
        case "かもしれない", "かも知れない":
            step = Step("かも＋しれない", "A tentative possibility, with 知れる in the negative")
        case "だから":
            step = Step("だ＋から", "から gives a reason or introduces its consequence, “so”")
        case "だけど":
            step = Step("だ＋けど", "けど adds contrast or leaves the next thought implied")
        case "だが":
            step = Step("だ＋が", "が connects the statement to a contrasting or qualifying thought")
        case "ですが":
            step = Step("です＋が", "が adds contrast or introduces a point politely")
        case "なのに":
            step = Step("な＋のに", "な links a noun or な-adjective to のに, meaning “even though”")
        case "のに":
            step = Step("の＋に", "のに can mark contrast. Before a purpose or use, の turns a clause into a noun and に marks its role")
        case "でも":
            step = Step("で＋も", "も can add “also” or “even” to で. As a conjunction, でも means “but”")
        case "では":
            if followedBy("なじし") { return nil }
            step = Step("で＋は", "は highlights or contrasts what で marks. As a transition, では can mean “well then”")
        case "には":
            if followedBy("じしまいっなさるずた") { return nil }
            step = Step("に＋は", "は makes the target, place, or purpose marked by に a topic or contrast")
        case "とは":
            if followedBy("じしなっ") { return nil }
            step = Step("と＋は", "は singles out what と marks, often the term being defined")
        case "にも":
            if followedBy("うっらんどちつのと") { return nil }
            step = Step("に＋も", "も adds “also” or “even” to what に marks")
        case "よりも":
            step = Step("より＋も", "も emphasizes the comparison marked by より")
        case "とか":
            if followedBy("なもらんがきけ") { return nil }
            step = Step("と＋か", "と and か can introduce an example, a list, or an uncertain quotation")
        case "という", "と言う":
            step = Step("と＋いう", "と marks what is said or what something is called")
        case "こういう", "こう言う", "そういう", "そう言う", "ああいう", "ああ言う", "どういう", "どう言う":
            step = Step("こそあど＋いう", "いう links こう, そう, ああ or どう to a noun to describe or ask about its kind")
        case "それじゃ", "それじゃあ":
            step = Step("それ＋じゃ", "Spoken それでは, often used to move on or say goodbye")
        case "それなら":
            step = Step("それ＋なら", "なら takes the previous point as a condition, “if so”")
        case "これで", "それで":
            if followedBy("すし") { return nil }
            step = Step("指示語＋で", "で marks the means or circumstance. それで can also introduce a consequence")
        case "それでも":
            step = Step("それ＋でも", "でも keeps the previous situation in view while introducing a contrast")
        case "これから", "それから":
            step = Step("指示語＋から", "から marks a starting point in time or a transition to what follows")
        case "実は":
            step = Step("実＋は", "は introduces the actual situation as a topic, “in fact”")
        case "ように", "様に":
            step = Step("よう＋に", "に gives よう an adverbial role, expressing manner, a model, or a goal")
        case "ような", "様な":
            if followedBy("ら") { return nil }
            step = Step("よう＋な", "な connects よう to a noun to describe a resemblance")
        case "ようだ", "様だ":
            if followedBy("っろ") { return nil }
            step = Step("よう＋だ", "だ turns よう into a statement about an impression or resemblance")
        case "みたいな":
            if followedBy("ら") { return nil }
            step = Step("みたい＋な", "な links みたい to the noun being compared")
        case "みたいだ":
            if followedBy("っろ") { return nil }
            step = Step("みたい＋だ", "だ makes みたい a statement of resemblance or appearance")
        case "何か", "誰か", "どこか", "どれか", "どっちか":
            if followedBy("らなもしい") { return nil }
            step = Step("疑問語＋か", "か makes a question word indefinite, as in 誰か “someone”")
        case "何も", "誰も", "どこも", "どれも", "いつも":
            step = Step("疑問語＋も", "も extends the meaning to all possibilities, or none with a negative verb")
        case "何でも", "誰でも", "どこでも", "いつでも", "どれでも":
            step = Step("疑問語＋でも", "でも allows any choice, as in 誰でも “anyone”")
        case "一緒に", "いっしょに":
            step = Step("一緒＋に", "に makes 一緒 describe how an action is done, “together”")
        case "一人で", "自分で", "ひとりで":
            if followedBy("すし") { return nil }
            step = Step("名詞＋で", "で describes doing something alone or by oneself")
        case "今まで", "そこまで", "これまで":
            step = Step("名詞＋まで", "まで marks a limit in time, place, or degree")
        case "時に", "先に", "後に":
            step = Step("時点＋に", "に marks when something happens")
        case "勝手に", "本当に", "確かに", "急に", "別に":
            step = Step("な形容詞＋に", "Adverbial form of a な-adjective")
        case "すぐに", "直ぐに":
            step = Step("すぐ＋に", "に reinforces すぐ as an adverb, meaning right away or nearby")
        case "方がいい", "ほうがいい", "方が良い":
            step = Step("方＋が＋いい", "が singles out the preferable alternative, often giving advice")
        case "そうだね":
            step = Step("そう＋だ＋ね", "そう means that way, followed by the copula and ね for agreement")
        case "そうですね":
            step = Step("そう＋です＋ね", "そう means that way, followed by the copula and ね for agreement")
        case "そうかも":
            step = Step("そう＋かも", "そう with tentative かも means that may be so")
        case "そうなの":
            step = Step("そう＋な＋の", "そう followed by linking な and explanatory の")
        case "これだけ", "それだけ", "あれだけ":
            step = Step("指示語＋だけ", "だけ limits the amount to what is indicated")
        case "これも", "それも", "あれも":
            step = Step("指示語＋も", "も adds the indicated thing")
        case "これが", "それが", "あれが":
            step = Step("指示語＋が", "が marks the indicated thing as subject")
        case "こうやって", "そうやって", "どうやって", "ああやって":
            step = Step("こそあど＋やって", "A word indicating manner followed by the て-form of やる")
        case "こんなに", "そんなに", "あんなに", "どんなに":
            step = Step("程度＋に", "に turns the degree expression into an adverb")
        case "これまでに", "それまでに":
            step = Step("まで＋に", "までに sets a deadline or limit")
        case "しかない":
            step = Step("しか＋ない", "しか with the negative ない excludes alternatives")
        case "ことになる":
            step = Step("こと＋に＋なる", "こと makes a noun of the preceding clause and になる gives the outcome")
        case "気になる":
            step = Step("気＋に＋なる", "気 refers to the mind or attention, になる indicates a change")
        case "はずがない":
            step = Step("はず＋が＋ない", "が marks はず as what ない denies, ruling out the possibility")
        case "ことはない":
            step = Step("こと＋は＋ない", "は singles out the nominalized action and ない negates it")
        case "やるな":
            step = Step("やる＋な", "な after やる can prohibit an action or express admiration")
        case "かなー", "かな〜":
            step = Step("か＋な", "A question with reflective な, often meaning “I wonder”")
        case "かもね":
            step = Step("かも＋ね", "かも marks possibility and ね invites agreement")
        case "だよな":
            step = Step("だ＋よ＋な", "The copula with emphatic よ and agreement-seeking な")
        case "ものか", "もんか":
            step = Step("もの＋か", "もの or its contraction もん followed by rhetorical か")
        case "かね", "かねえ", "かねぇ":
            step = Step("か＋ね", "Question particle か followed by an appeal for agreement")
        case "でしょう":
            step = Step("です＋推量", "Tentative or confirmation-seeking form of です")
        case "ので":
            step = Step("の＋で", "ので introduces a reason, with の linking the clause to で")
        case "のだ":
            step = Step("の＋だ", "の presents the situation and だ makes it an explanation")
        case "であれば":
            step = Step("で＋あれば", "Conditional form of the copula である")
        case "といって", "と言って":
            step = Step("と＋言って", "Quotative と with the て-form of 言う")
        case "というのは", "と言うのは":
            step = Step("という＋の＋は", "という names what の turns into a topic marked by は")
        case "それに", "これに", "あれに":
            step = Step("指示語＋に", "に indicates a target or an addition")
        case "他に", "ほかに":
            step = Step("ほか＋に", "に marks what is outside or in addition to the previous item")
        case "誰にも", "何にも", "どこにも":
            step = Step("疑問語＋にも", "に marks a target or place and も extends the scope")
        case "なんの":
            step = Step("疑問語＋の", "の links the question word to the following noun")
        case "ホントに", "ほんとに":
            step = Step("な形容詞＋に", "Adverbial form of a な-adjective")
        case "今の", "前の", "次の":
            step = Step("時点＋の", "の links a time or sequence word to the following noun")
        case "ために", "為に":
            step = Step("ため＋に", "ため marks a purpose, benefit or cause, with に linking it to the action")
        case "よな":
            step = Step("よ＋な", "よ adds emphasis and な seeks agreement or reflects aloud")
        case "たまるか", "堪まるか":
            step = Step("たまる＋か", "か makes たまる (stand or endure) a rhetorical refusal")
        case "このへん", "そのへん", "どのへん", "あのへん", "この辺", "その辺", "どの辺", "あの辺":
            if followedBy("な") { return nil }
            step = Step("指示語＋辺", "辺 means the vicinity indicated by the preceding word")
        case "誰が", "何が", "どれが":
            step = Step("疑問語＋が", "が marks the question word as the subject")
        case "何の", "誰の":
            step = Step("疑問語＋の", "の links the question word to the following noun")
        case "このまま", "そのまま", "あのまま":
            step = Step("指示語＋まま", "まま keeps the indicated state unchanged")
        case "こうして", "そうして", "どうして", "ああして":
            step = Step("こそあど＋して", "A word for how something is done plus して, the て-form of する")
        case "今から", "後から", "さっきから":
            step = Step("時点＋から", "から marks the starting time")
        case "お店", "お花", "お話", "お茶", "お金", "お水", "お酒", "お菓子",
             "お弁当", "お風呂", "お仕事", "お名前", "お時間", "お友達", "お客様",
             "お兄さん", "お姉さん", "お父さん", "お母さん":
            step = Step("お＋名詞", "お adds politeness or familiarity to the noun")
        case "これ以上", "それ以上", "あれ以上":
            step = Step("指示語＋以上", "以上 gives the indicated amount as a lower bound")
        case "彼ら", "彼等":
            step = Step("代名詞＋ら", "ら marks a group")
        case "ぼくたち", "わたしたち", "おれたち", "おまえたち", "お前たち", "お前達",
             "私達", "私たち", "僕達", "僕たち", "俺達", "俺たち", "彼達", "彼たち", "彼女達", "彼女たち", "君達", "君たち", "あなた達",
             "あなたたち":
            step = Step("代名詞＋たち", "たち marks a group including the person named")
        case "かもしんない", "かも知んない":
            step = Step("かも＋しんない", "Spoken かもしれない, with れ shortened to ん")
        case "っていう", "って言う":
            step = Step("って＋いう", "って is the spoken quotation marker in place of と")
        case "どうしたの":
            step = Step("どう＋した＋の", "の asks for an explanation of what happened")
        case "ありがとうございます":
            step = Step("ありがとう＋ございます", "ございます makes the thanks polite")
        case "ありがとうございました":
            step = Step("ありがとう＋ございました", "The polite past form of ございます thanks someone for something already done")
        default: return nil
        }
        guard scan.hasPrefix(top), hits.first?.trace.isEmpty == true else { return nil }
        func alias(_ term: String) -> Bool {
            switch top {
            case "すぐに": return term == "直ぐに"
            case "このへん": return term == "此の辺" || term == "この辺"
            case "そのへん": return term == "其の辺" || term == "その辺"
            case "あのへん": return term == "彼の辺" || term == "あの辺"
            case "どのへん": return term == "何の辺" || term == "どの辺"
            case "なんの": return term == "何の"
            case "ほんとに", "ホントに": return term == "本当に"
            case "ために": return term == "為に" || term == "爲に"
            case "たまるか": return term == "堪まるか"
            case "ひとりで": return term == "独りで" || term == "一人で" || term == "１人で"
            case "わたしたち": return term == "私たち" || term == "私達"
            case "ぼくたち": return term == "僕たち" || term == "僕達"
            case "おれたち": return term == "俺たち" || term == "俺達"
            case "おまえたち": return term == "お前達" || term == "お前たち"
            case "いっしょに": return term == "一緒に"
            case "っていう": return term == "って言う"
            case "かもしんない": return term == "かも知んない"
            case "ありがとうございます": return term == "有り難うございます"
            case "ありがとうございました": return term == "有り難うございました"
            case "じゃないか": return term == "じゃ無いか"
            case "かもしれない": return term == "かも知れない"
            case "ほうがいい": return term == "方がいい"
            case "いつも": return term == "何時も"
            case "という": return term == "と言う"
            case "ようだ": return term == "様だ"
            case "ように": return term == "様に"
            case "ような": return term == "様な"
            case "こういう": return term == "こう言う"
            case "そういう": return term == "そう言う"
            case "ああいう": return term == "ああ言う"
            case "どういう": return term == "どう言う"
            default: return false
            }
        }
        for row in hits {
            guard matched(row) == top else { break }
            let term = expression(row)
            if (term == top || alias(term)), row.trace.isEmpty {
                return extending(row, to: top, steps: [step])
            }
        }
        return nil
    }

    /// Extend only a real base entry, e.g. だ in だったん rather than 脱炭.
    static func grammarEnding(complete: Bool = true, precedingText: String = "", top: String, scan: String,
                              hits: [LookupResult]) -> LookupResult? {
        guard scan.utf16.count >= 2, let first = scan.unicodeScalars.first, "んのなだごほ関でよ".unicodeScalars.contains(first) else { return nil }
        func literal(_ base: String, _ word: String, _ name: String, _ gloss: String) -> LookupResult? {
            for row in hits where matched(row) == base && row.trace.isEmpty {
                let term = expression(row)
                guard term == base || (base == "ほうがいい" && term == "方がいい") else { continue }
                return extending(row, to: word, steps: [Step(name, gloss)])
            }
            return nil
        }
        if complete, scan.utf16.count <= 8 {
            var tail = scan[...]
            while let last = tail.last, "。！？!?…．.」』".contains(last) { tail = tail.dropLast() }
            switch tail {
            case "だよ": return literal("だ", "だよ", "だ＋よ", "The plain copula だ followed by emphatic よ")
            case "だわ": return literal("だ", "だわ", "だ＋わ", "わ gives a plain statement a personal, often emphatic tone")
            case "だな": return literal("だ", "だな", "だ＋な", "な adds reflection or a request for agreement to a plain statement")
            case "だね": return literal("だ", "だね", "だ＋ね", "ね invites agreement with a plain statement")
            case "だと": return literal("だ", "だと", "だ＋と", "と quotes a statement, often echoing it in surprise at the end of a sentence")
            case "だっけ": return literal("だっけ", "だっけ", "だ＋っけ", "っけ signals that the speaker is trying to remember or confirm something")
            case "だが": return literal("だが", "だが", "だ＋が", "が connects the statement to a contrasting or qualifying thought")
            case "んだい": return literal("んだ", "んだい", "んだ＋い", "い adds emphasis to an informal question with explanatory んだ")
            case "んだよな": return literal("んだ", "んだよな", "んだ＋よ＋な", "よ emphasizes the explanation and な seeks agreement or reflects aloud")
            case "んだよね": return literal("んだ", "んだよね", "んだ＋よ＋ね", "よ stresses the explanation and ね invites agreement")
            case "んだろうか": return literal("んだ", "んだろうか", "んだろう＋か", "か turns a tentative explanation into a question, often “I wonder”")
            case "のだよ": return literal("のだ", "のだよ", "のだ＋よ", "よ emphasizes the explanation expressed by のだ")
            case "のだね": return literal("のだ", "のだね", "のだ＋ね", "ね invites agreement with the explanation expressed by のだ")
            case "ですね": return literal("です", "ですね", "です＋ね", "ね invites agreement with a polite statement")
            case "ですか": return literal("ですか", "ですか", "です＋か", "か turns the polite statement into a question")
            case "ですし": return literal("です", "ですし", "です＋し", "し adds a reason or point to a polite statement, often leaving another implied")
            case "ですから": return literal("ですから", "ですから", "です＋から", "から presents a polite statement as a reason")
            case "んですか": return literal("んです", "んですか", "んです＋か", "か makes a polite question asking for an explanation")
            case "んですね": return literal("んです", "んですね", "んです＋ね", "ね seeks agreement or signals understanding after a polite explanation")
            case "よな": return literal("よな", "よな", "よ＋な", "よ adds emphasis and な seeks agreement or reflects aloud")
            default: break
            }
        }
        switch top {
        case "なのか":
            // 七日 is a real homophone. Keep it in a date or at the start of a clause.
            if scan == "なのか", let before = precedingText.unicodeScalars.last, before.properties.numericType != .decimal,
               !"月日らの零〇一二三四五六七八九十".unicodeScalars.contains(before) {
                return literal("なの", "なのか", "なの＋か", "か turns explanatory なの into a question")
            }
        case "のこ":
            if scan.hasPrefix("のこと"), !scan.hasPrefix("のことば"), !precedingText.isEmpty {
                return literal("の", "のこと", "の＋こと", "の connects the preceding noun to こと, the matter or person in question")
            }
        case "の":
            if scan == "のね" { return literal("の", "のね", "の＋ね", "Explanatory の with ね seeking confirmation") }
            if scan.hasPrefix("のほうが") || scan.hasPrefix("のほうに") {
                return literal("の", "のほう", "の＋ほう", "の links the preceding word to ほう, a side or alternative")
            }
        case "なんだか":
            if scan.hasPrefix("なんだから") {
                return literal("なんだ", "なんだから", "なんだ＋から", "から gives a reason after explanatory なんだ")
            }
        case "んじゃ":
            if scan.hasPrefix("んじゃない") {
                return literal("んじゃ", "んじゃない", "んじゃ＋ない", "Spoken のではない. It can deny an explanation or ask for confirmation")
            }
        case "なんだ":
            if scan.hasPrefix("なんだろう") {
                return literal("なんだ", "なんだろう", "なんだろう", "The ending だろう adds uncertainty to なんだ, often “I wonder what it is”")
            }
            if scan.hasPrefix("なんだけど") {
                return literal("なんだ", "なんだけど", "なんだ＋けど", "けど adds contrast or softens an explanation after a noun or な-adjective")
            }
            if scan == "なんだろ" {
                return literal("なんだ", "なんだろ", "なんだろ", "Shortened なんだろう, often “I wonder what it is”")
            }
            if scan == "なんだよ" {
                return literal("なんだ", "なんだよ", "なんだ＋よ", "よ emphasizes an explanation or a question with 何だ")
            }
            if scan == "なんだね" {
                return literal("なんだ", "なんだね", "なんだ＋ね", "ね seeks agreement or shows understanding after なんだ")
            }
        case "のだ":
            if scan == "のだろうか" {
                return literal("のだ", "のだろうか", "のだろう＋か", "か turns the tentative explanation into a question")
            }
            if scan.hasPrefix("のだろう") {
                return literal("のだ", "のだろう", "の＋だろう", "Explanatory の followed by tentative だろう, often expressing a question to oneself")
            }
            if scan == "のだ" {
                return literal("のだ", "のだ", "の＋だ", "の presents the situation and だ makes it an explanation")
            }
        case "ほうがいい":
            if scan.hasPrefix("ほうがいい") {
                return literal("ほうがいい", "ほうがいい", "方＋が＋いい", "が singles out the preferable alternative, often giving advice")
            }
        case "だったん":
            if scan.hasPrefix("だったんだ") || scan.hasPrefix("だったんで") || scan.hasPrefix("だったんじゃ") {
                return literal("だ", "だったん", "だった＋ん", "Past だった followed by explanatory ん, short for の")
            }
        case "のかし":
            if scan.hasPrefix("のかしら") {
                return literal("の", "のかしら", "の＋かしら", "かしら adds a tentative question or a sense of wondering to の")
            }
        case "んだ":
            if scan.hasPrefix("んだろう") {
                return literal("んだ", "んだろう", "んだろう", "Tentative だろう in place of だ in the explanatory んだ")
            }
            if scan.hasPrefix("んだけど") {
                return literal("んだ", "んだけど", "んだ＋けど", "けど adds contrast to a spoken explanation or leaves the next thought implied")
            }
            if scan.hasPrefix("んだから") {
                return literal("んだ", "んだから", "んだ＋から", "から presents the explanation as a reason")
            }
            if scan.hasPrefix("んだって") {
                return literal("んだ", "んだって", "んだ＋って", "って marks the explanation as quoted or repeated speech")
            }
            if scan.hasPrefix("んだもん") {
                return literal("んだ", "んだもん", "んだ＋もん", "Casual もの shortened to もん gives a reason or justification")
            }
            if scan == "んだろ" {
                return literal("んだ", "んだろ", "んだろ", "Casual んだろう with the last vowel shortened")
            }
            if scan == "んだよ" {
                return literal("んだ", "んだよ", "んだ＋よ", "よ emphasizes a spoken explanation")
            }
            if scan == "んだぞ" {
                return literal("んだ", "んだぞ", "んだ＋ぞ", "ぞ gives a spoken explanation forceful emphasis")
            }
            if scan == "んだな" {
                return literal("んだ", "んだな", "んだ＋な", "な adds reflection or emphasis to a spoken explanation")
            }
            if scan == "んだね" {
                return literal("んだ", "んだね", "んだ＋ね", "ね seeks agreement or shows understanding of an explanation")
            }
        case "んです":
            if scan == "んですよ" {
                return literal("んです", "んですよ", "んです＋よ", "よ emphasizes a polite explanation")
            }
        case "ご一緒":
            if scan.hasPrefix("ご一緒に") {
                return literal("ご一緒", "ご一緒に", "ご一緒＋に", "に marks how something is done. ご makes 一緒 polite")
            }
        case "関係ない":
            if scan.hasPrefix("関係ない") {
                return literal("関係ない", "関係ない", "関係＋ない", "ない indicates that a connection or relevance is absent")
            }
        case "だ":
            if scan == "だよー" {
                return literal("だ", "だよー", "だ＋よー", "よ adds emphasis and ー draws out the final vowel")
            }
            if scan == "だよぉ" {
                return literal("だ", "だよぉ", "だ＋よぉ", "よ adds emphasis and ぉ draws out the final vowel")
            }
            if scan == "だぞ" {
                return literal("だ", "だぞ", "だ＋ぞ", "ぞ adds forceful emphasis to a plain statement")
            }
        case "なので":
            if scan.hasPrefix("なので") && !scan.hasPrefix("なのです") && !scan.hasPrefix("なのでし") {
                return literal("なので", "なので", "な＋ので", "な links a noun or な-adjective to the reason marker ので")
            }
        case "だって":
            if scan.hasPrefix("だって") {
                return literal("だって", "だって", "だ＋って", "って can quote a plain statement. だって can also mean “even”, “but”, or “because”")
            }
        case "だい":
            if scan == "だい" {
                return literal("だい", "だい", "だ＋い", "In a casual question, い adds emphasis to だ")
            }
        default: break
        }
        return nil
    }
}
