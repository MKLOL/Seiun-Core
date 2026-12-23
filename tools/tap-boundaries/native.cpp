// SPDX-License-Identifier: GPL-2.0-or-later
#include <hoshidicts.h>
#include <iostream>
#include <string>
#include <string_view>
#include <climits>
#include <sstream>
#include <algorithm>
#include <cctype>
int main(int argc, char** argv) {
    if (argc < 2 || argc > 3) return 1;
    std::ios_base::sync_with_stdio(false);
    std::cin.tie(nullptr);
    DictionaryQuery q;
    q.add_term_dict(argv[1]);
    if (argc > 2) q.add_freq_dict(argv[2]);
    Deinflector d;
    Lookup l(q, d);
    if (l.lookup("食べた").empty()) return 2;
    std::string s;
    while (std::getline(std::cin, s)) {
        std::cout << s;
        const int limit = s.starts_with("しよう") || s.starts_with("したい") ? 64 : 16;
        for (const auto &m : l.lookup(s, argc > 2 ? limit : INT_MAX, 16)) {
            std::cout << '\t' << m.matched << '|' << m.term.expression << '|';
            bool adjNa = false, vs = false, verb = false, adjI = false, name = false;
            for (const auto& g : m.term.glossaries) {
                if ((" " + g.definition_tags + " ").find(" adj-na ") != std::string::npos) adjNa = true;
                if ((" " + g.definition_tags + " ").find(" vs ") != std::string::npos) vs = true;
                static constexpr std::string_view names = "jmnedict";
                const bool jmnedict = g.dict_name.size() >= names.size() &&
                    std::equal(names.begin(), names.end(), g.dict_name.begin(),
                        [](char a, unsigned char b) { return a == std::tolower(b); });
                std::istringstream input(g.definition_tags);
                std::string tag;
                while (input >> tag) {
                    verb |= tag.rfind("v1", 0) == 0 || tag.rfind("v5", 0) == 0 ||
                        tag.rfind("vs-", 0) == 0 || tag == "vk" || tag == "vz";
                    adjI |= tag == "adj-i" || tag == "adj-ix";
                    name |= tag == "surname" || tag == "given" || tag == "person" ||
                        (jmnedict && (tag == "fem" || tag == "masc"));
                }
            }
            std::cout << (verb ? "B" : "") << (adjI ? "I" : "") << (name ? "N" : "")
                      << (adjNa ? "A" : "") << (vs ? "V|" : "|");
            for (const auto& step : m.trace) std::cout << step.name << "~";
        }
        std::cout << '\n';
    }
}
