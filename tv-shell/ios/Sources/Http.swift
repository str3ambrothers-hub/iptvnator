import Foundation

struct HttpRequest {
    var method: String
    var path: String
    var query: [String: String]
    var body: Data
}

struct HttpResponse {
    var status: Int
    var contentType: String
    var body: Data
    var headers: [String: String] = [:]

    static func json(_ status: Int, _ object: Any) -> HttpResponse {
        let data = (try? JSONSerialization.data(withJSONObject: object, options: [.fragmentsAllowed])) ?? Data("{}".utf8)
        return HttpResponse(status: status, contentType: "application/json; charset=utf-8", body: data)
    }

    static func text(_ status: Int, _ message: String) -> HttpResponse {
        HttpResponse(status: status, contentType: "text/plain; charset=utf-8", body: Data(message.utf8))
    }

    static func error(_ message: String, _ status: Int) -> HttpResponse {
        json(status, ["message": message, "status": status])
    }
}

/// JavaScript's encodeURIComponent (the Android backend uses the same set).
func encodeURIComponent(_ value: String) -> String {
    var allowed = CharacterSet.alphanumerics
    allowed.insert(charactersIn: "-_.!~*'()")
    return value.addingPercentEncoding(withAllowedCharacters: allowed) ?? value
}

func withQuery(_ url: String, _ params: [(String, String)]) -> String {
    var out = url
    var first = !url.contains("?")
    for (k, v) in params {
        out += (first ? "?" : "&") + encodeURIComponent(k) + "=" + encodeURIComponent(v)
        first = false
    }
    return out
}
