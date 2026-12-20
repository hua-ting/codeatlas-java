package demo;

import org.apache.ibatis.annotations.Mapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@Mapper
interface CatalogMapper {
    int find(long id);
    int add(long id);
    int change(long id);
    int remove(long id);
    int search(String name);
    int fragment(long id);
    int substituted(String column);
    int database(long id);
    int missing(long id);
}

@RestController
class CatalogController {
    @GetMapping("/catalog")
    void inspect(CatalogMapper mapper) {
        mapper.find(1L);
        mapper.add(1L);
        mapper.change(1L);
        mapper.remove(1L);
        mapper.search("sample");
        mapper.fragment(1L);
        mapper.substituted("name");
        mapper.database(1L);
        mapper.missing(1L);
    }
}
