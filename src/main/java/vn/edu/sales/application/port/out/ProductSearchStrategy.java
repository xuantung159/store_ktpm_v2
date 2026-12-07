package vn.edu.sales.application.port.out;

/**
 * Cách tìm kiếm sản phẩm ACTIVE công khai (Task 3.3, cờ PRODUCT_SEARCH_MODE).
 * Mọi cách tìm đều sắp xếp theo id giảm dần để hai kiểu phân trang cho cùng một thứ tự.
 *
 * <p>{@code query} đã được trim, không null và dài tối đa 100 ký tự; rỗng nghĩa là liệt kê tất cả.
 */
public interface ProductSearchStrategy {

    /** Phân trang OFFSET: trang {@code page} (từ 0) gồm {@code size} phần tử. */
    ProductPage search(String query, int page, int size);

    /**
     * Phân trang keyset: chỉ lấy sản phẩm có {@code id < afterId}, tức trang kế tiếp sau phần tử
     * cuối của trang trước. Không phải bỏ qua OFFSET dòng nên không chậm dần ở trang sâu.
     * {@code page} trong kết quả luôn là 0; {@code totalElements} là tổng của cả bộ kết quả.
     */
    ProductPage searchAfter(String query, long afterId, int size);
}