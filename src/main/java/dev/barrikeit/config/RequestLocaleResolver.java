package dev.barrikeit.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpHeaders;
import org.springframework.web.servlet.LocaleResolver;

/**
 * The language of a request's texts: the {@code language} parameter, or else {@code
 * Accept-Language}. It is not remembered, because the application has no HTTP session.
 *
 * <p>The answer is always one of the languages that have texts: English for any other, whatever the
 * server's own language is.
 */
public class RequestLocaleResolver implements LocaleResolver {

  private static final String PARAMETER = "language";
  private static final Locale DEFAULT = Locale.ENGLISH;
  private static final List<Locale> SUPPORTED = List.of(DEFAULT, Locale.of("es"));

  @Override
  public Locale resolveLocale(HttpServletRequest request) {
    String languages = request.getParameter(PARAMETER);
    if (languages == null) {
      // Not request.getLocales(): without the header it answers the server's own language
      languages = String.join(",", Collections.list(request.getHeaders(HttpHeaders.ACCEPT_LANGUAGE)));
    }
    return bestSupported(languages);
  }

  private static Locale bestSupported(String languages) {
    try {
      Locale best = Locale.lookup(Locale.LanguageRange.parse(languages), SUPPORTED);
      return best != null ? best : DEFAULT;
    } catch (IllegalArgumentException e) { // not a list of languages
      return DEFAULT;
    }
  }

  @Override
  public void setLocale(HttpServletRequest request, HttpServletResponse response, Locale locale) {
    throw new UnsupportedOperationException("The language is chosen in each request");
  }
}
