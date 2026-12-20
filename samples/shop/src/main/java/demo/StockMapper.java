package demo;

import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface StockMapper {
    int decrease(long sku, int quantity);
}
