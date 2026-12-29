package eu.kalafatic.evocode.harness.change;

/**
 * Backward-compatible alias kept for API stability during the WP5.7 refactoring. The
 * authoritative contract is {@link eu.kalafatic.evocode.core.service.ReviewService}.
 *
 * @deprecated use {@link eu.kalafatic.evocode.core.service.ReviewService}
 */
@Deprecated
public interface ReviewService extends eu.kalafatic.evocode.core.service.ReviewService {
}
