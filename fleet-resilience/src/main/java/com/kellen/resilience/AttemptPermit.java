package com.kellen.resilience;

/**
 * 熔断放行的一次尝试：结束时按设计稿“什么算失败”登记一次结果，只认第一次登记。
 *
 * <p>三种结果：对方答了（含业务错误）是成功；没按时答、断开、过载是失败；没发出去、本地拒绝、调用方取消是不计。
 * 试探状态下“不计”会把唯一的试探名额还回去，下一个请求接着试探。</p>
 */
public interface AttemptPermit {

    /** 什么也不记的空许可：{@code off} 档用它。 */
    AttemptPermit NONE = new AttemptPermit() {
        @Override
        public void succeeded() {
        }

        @Override
        public void failed(String category) {
        }

        @Override
        public void ignored() {
        }
    };

    /**
     * 对方答了：正常返回，或者业务错误、鉴权拒绝、500 等。
     */
    void succeeded();

    /**
     * 没等到回答，或者对方说自己不行。
     *
     * @param category 失败类别，只用 {@code timeout}、{@code disconnected}、{@code connect}、{@code overloaded}、{@code unsent}
     *                 五个词，打开熔断时写进日志
     */
    void failed(String category);

    /**
     * 不计：请求没发出去、本地拒绝、调用方取消。
     */
    void ignored();
}
