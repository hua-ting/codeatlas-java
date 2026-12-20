package demo;

import org.springframework.stereotype.Service;

@Service
public class DefaultOrderService implements OrderService {
    private final StockMapper stockMapper;
    public DefaultOrderService(StockMapper stockMapper) { this.stockMapper = stockMapper; }

    @Override
    public boolean place(long sku, int quantity) {
        if (quantity <= 0) return false;
        return stockMapper.decrease(sku, quantity) == 1;
    }
}
