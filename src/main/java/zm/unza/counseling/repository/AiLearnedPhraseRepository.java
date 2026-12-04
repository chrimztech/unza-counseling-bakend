package zm.unza.counseling.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import zm.unza.counseling.entity.AiLearnedPhrase;

import java.util.List;
import java.util.Optional;

public interface AiLearnedPhraseRepository extends JpaRepository<AiLearnedPhrase, Long> {
    List<AiLearnedPhrase> findByStatus(String status);
    Optional<AiLearnedPhrase> findByPhrase(String phrase);
}
