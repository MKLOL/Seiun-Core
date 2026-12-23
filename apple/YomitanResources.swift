import Foundation

public enum YomitanResources {
    public struct DictionarySource: Decodable, Sendable {
        public let id: String
        public let name: String
        public let type: String
        public let indexUrl: String
        public let appleIndexUrl: String?
        public let starter: Bool
    }
    private static func resource(_ name: String, _ ext: String) -> URL {
        guard let url = Bundle.module.url(forResource: name, withExtension: ext) else {
            preconditionFailure("Missing Sui Study resource: \(name).\(ext)")
        }
        return url
    }
    public static let catalog = try! JSONDecoder().decode([DictionarySource].self,
        from: Data(contentsOf: resource("dictionaries", "json")))
    public static let videoPopupScript = ["popup-common", "popup-apple", "popup-kana"].map {
        try! String(contentsOf: resource($0, "js"), encoding: .utf8)
    }.joined(separator: "\n")
    public static let popupStyle = try! String(contentsOf: resource("popup", "css"), encoding: .utf8)
}
